(ns graphden.input.surface-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [graphden.crud.structured-input :as structured]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.core :as input]
    [graphden.input.surface :as surface]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]))


(defn- ref-fixture
  []
  (let [[owner target root result-record target-input user result-name input-name edge] (repeatedly 9 random-uuid)
        text (:text (ids/primitive-fn-ids))]
    {:owner owner :target target :user user :result-name result-name :input-name input-name :edge edge
     :context (context/build-context
                {:fns {owner {:input-type-fn-id root} target {:input-type-fn-id target-input}}
                 :signatures {target {:return {:name :text}}}
                 :members {root [{:slot-id user :position 0}]
                           result-record [{:slot-id result-name :position 0}]
                           target-input [{:slot-id input-name :position 0}]}
                 :fields {user {:id user :name "user" :required true :type-fn-id result-record}
                          result-name {:id result-name :name "name" :required true :type-fn-id text}
                          input-name {:id input-name :name "name" :required true :type-fn-id text}}
                 :bindings {edge {:id edge :fn-id owner :scope-path [] :target-path [user]
                                  :expression-kind "ref" :ref-fn-id target}}})}))


(def options {:name->id {} :binding-id (fn [_ _] (random-uuid))})


(deftest read-view-refuses-deferred-binding-types-test
  (let [{:keys [owner target context]} (ref-fixture)
        ctx (-> context
                (assoc-in [:fns target :return-type-fn-id] (:any (ids/primitive-fn-ids)))
                (assoc-in [:signatures target :return] :any))
        graph (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding})]
    (is (= :checked (:status graph)))
    (is (= [:container-type] (mapv :kind (:obligations graph))))
    (is (= {:status :unavailable} (structured/project ctx owner)))))


(deftest incremental-binding-preserves-existing-occupancy-test
  (let [{:keys [owner context]} (ref-fixture)
        public (:public-input (analysis/analyze-effective-input context owner))
        state (surface/bind-input context public {:user {:name "Ada"}} options)]
    (is (= (:bindings public) (surface/bind-input context public {} options)))
    (is (= state (surface/bind-input context public state {} options)))
    (is (thrown? clojure.lang.ExceptionInfo
          (surface/bind-input context public state {:user {:name "Grace"}} options)))))


(deftest dependency-input-name-never-reopens-the-same-named-result-field-test
  (let [{:keys [owner user result-name input-name edge context]} (ref-fixture)
        graph (analysis/analyze-effective-input context owner)
        public (:public-input graph)
        state (surface/bind-input context public {:user {:name "Ada"}} options)]
    (is (= {:user {:name :text}} (get-in public [:root :type])))
    (is (= :reference-inputs (get-in public [:routes [:user] :kind])))
    (is (= [[owner [edge]] [input-name]] (get-in public [:routes [:user :name] :address])))
    (is (= "Ada" (get-in state [[[owner [edge]] [input-name]] :expression :value])))
    (is (= edge (get-in state [[[owner []] [user]] :binding-id])))
    (is (not (contains? state [[owner []] [user result-name]])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured input binding"
          (input/bind-input
            (get-in graph [:scopes [] :declared-contract]) (:bindings public) [owner []]
            {:kind :partial :fields {user {:kind :partial
                                           :fields {result-name {:kind :value :value "Ada" :binding-id (random-uuid)}}}}})))))


(deftest reference-groups-and-stale-surfaces-cannot-be-bound-as-result-values-test
  (let [{:keys [owner context]} (ref-fixture)
        public (:public-input (analysis/analyze-effective-input context owner))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not resolve"
          (surface/bind-input context public {:user [:value {:name "Ada"}]} options)))
    (let [error (try (surface/bind-input (assoc context :snapshot-id (random-uuid)) public
                                         {:user {:name "Ada"}} options)
                     (catch clojure.lang.ExceptionInfo e e))]
      (is (= :stale-input-surface (:code (ex-data error)))))))


(deftest renamed-reference-input-keeps-its-physical-reader-test
  (let [{:keys [owner edge input-name context]} (ref-fixture)
        name-row (random-uuid)
        ctx (assoc-in context [:bindings name-row]
                      {:id name-row :fn-id owner :scope-path [edge] :target-path [input-name]
                       :public-name "nickname" :value-present false})
        graph (analysis/analyze-effective-input ctx owner)
        public (:public-input graph)
        address [[owner [edge]] [input-name]]
        state (surface/bind-input ctx public {:user {:nickname "Ada"}} options)]
    (is (= {:user {:nickname :text}} (get-in public [:root :type])))
    (is (= address (get-in public [:routes [:user :nickname] :address])))
    (is (nil? (get-in public [:routes [:user :name]])))
    (is (= "Ada" (get-in state [address :expression :value])))))


(deftest renamed-record-member-preserves-the-whole-value-interface-test
  (let [[owner root record person name input-alias] (repeatedly 6 random-uuid)
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id root}}
               :members {root [{:slot-id person :position 0}] record [{:slot-id name :position 0}]}
               :fields {person {:id person :name "person" :type-fn-id record :required true}
                        name {:id name :name "name" :type-fn-id (ids/primitive-fn-id :text) :required true}}
               :bindings {input-alias {:id input-alias :fn-id owner :scope-path [] :target-path [person name]
                                       :public-name "nickname" :value-present false}}})
        graph (analysis/analyze-effective-input ctx owner)
        public (:public-input graph)
        state (surface/bind-input ctx public {:person [:value {:nickname "Ada"}]} options)]
    (is (= {:person {:nickname :text}} (get-in public [:root :type])))
    (is (= {:name "Ada"} (get-in state [[[owner []] [person]] :expression :value])))
    (is (thrown? clojure.lang.ExceptionInfo
          (surface/bind-input ctx public {:person [:value {:name "Ada"}]} options)))))


(deftest partial-record-surface-binds-only-unoccupied-children-test
  (let [[owner root person-type person name age binding] (repeatedly 7 random-uuid)
        primitives (ids/primitive-fn-ids)
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id root}}
               :members {root [{:slot-id person :position 0}]
                         person-type [{:slot-id name :position 0} {:slot-id age :position 1}]}
               :fields {person {:id person :name "person" :type-fn-id person-type :required true}
                        name {:id name :name "name" :type-fn-id (:text primitives) :required true}
                        age {:id age :name "age" :type-fn-id (:int primitives) :required true}}
               :bindings {binding {:id binding :fn-id owner :scope-path [] :target-path [person name]
                                   :expression-kind "value" :value-present true :value "Ada"}}})
        graph (analysis/analyze-effective-input ctx owner)
        public (:public-input graph)
        state (surface/bind-input ctx public {:person {:age 37}} options)]
    (is (= {:person {:age :int}} (get-in public [:root :type])))
    (is (= {:person {:name :text :age :int}} (get-in graph [:scopes [] :declared-contract :type])))
    (is (= 37 (get-in state [[[owner []] [person age]] :expression :value])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not resolve"
          (surface/bind-input ctx public {:person [:value {:age 37}]} options)))))


(deftest explicitly-exposed-reference-input-keeps-its-scope
  (let [{:keys [owner edge input-name context]} (ref-fixture)
        marker (random-uuid)
        ctx (assoc-in context [:bindings marker]
                      {:id marker :fn-id owner :scope-path [edge] :target-path [input-name]
                       :public-root true :public-name "nickname" :value-present false})
        graph (analysis/analyze-effective-input ctx owner)
        public (:public-input graph)
        address [[owner [edge]] [input-name]]
        bound (surface/bind-input ctx public {:nickname "Ada"} options)]
    (is (= {:nickname :text} (get-in public [:root :type])))
    (is (= address (get-in public [:routes [:nickname] :address])))
    (is (= "Ada" (get-in bound [address :expression :value])))
    (is (not (contains? (:routes public) [:user])))
    (is (thrown? clojure.lang.ExceptionInfo (surface/bind-input ctx public {:user {:nickname "Ada"}} options)))))


(deftest occupied-exposed-fields-keep-their-editor-path
  (let [{:keys [owner edge target input-name context]} (ref-fixture)
        [marker writer child] (repeatedly 3 random-uuid)
        row {:fn-id owner :scope-path [edge] :target-path [input-name]}
        ctx (-> context
                (assoc-in [:bindings marker] (assoc row :id marker :public-root true :public-name "nickname" :value-present false))
                (assoc-in [:signatures target :return] {:name :text}))
        analyze #(analysis/analyze-effective-input % owner {:check-expression check/check-input-binding})
        literal (assoc-in ctx [:bindings writer]
                          (assoc row :id writer :expression-kind "value" :value "Ada" :value-present true))
        bound (analyze literal)
        address [[owner [edge]] [input-name]]
        linked (-> ctx
                   (assoc-in [:fns child] (get-in ctx [:fns target]))
                   (assoc-in [:signatures child :return] :text)
                   (assoc-in [:bindings writer] (assoc row :id writer :expression-kind "ref" :ref-fn-id child :value-present false)))
        public (:public-input (analyze linked))]
    (is (= address (structured/rename-address ctx (analyze ctx) [:nickname])))
    (is (= address (structured/rename-address literal bound [:nickname])))
    (is (nil? (structured/rename-address literal bound [:user :nickname])))
    (is (= :reference-inputs (get-in public [:routes [:nickname] :kind])))
    (is (= [[owner [edge writer]] [input-name]] (get-in public [:routes [:nickname :name] :address])))
    (is (not (contains? (:routes public) [:user])))))


(deftest public-names-keep-the-declaration-order-of-their-reference
  (let [{:keys [owner edge input-name context]} (ref-fixture)
        [marker first-field last-field] (repeatedly 3 random-uuid)
        root (get-in context [:fns owner :input-type-fn-id])
        port (get-in context [:fields input-name])
        ctx (-> context
                (assoc-in [:fields first-field] (assoc port :id first-field :name "before"))
                (assoc-in [:fields last-field] (assoc port :id last-field :name "after"))
                (assoc-in [:members root 0 :position] 1)
                (update-in [:members root] into [{:slot-id last-field :position 2}
                                                 {:slot-id first-field :position 0}])
                (assoc-in [:bindings marker]
                          {:id marker :fn-id owner :scope-path [edge] :target-path [input-name]
                           :public-root true :public-name "nickname" :value-present false}))
        graph (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding})
        public (:public-input graph)
        fields (:fields (structured/project-analysis graph true))
        bound (surface/bind-input ctx public {:after "A" :nickname "B" :before "C"} options)]
    (is (= [:before :nickname :after] (mapv :name (get-in public [:root :fields]))))
    (is (= [:before :nickname :after] (mapv :name fields)))
    (is (= [[:before] [:nickname] [:after]] (mapv :bind-path fields) (mapv :rename-path fields)))
    (is (= "B" (get-in bound [[[owner [edge]] [input-name]] :expression :value])))
    (is (= "C" (get-in bound [[[owner []] [first-field]] :expression :value])))
    (is (= "A" (get-in bound [[[owner []] [last-field]] :expression :value])))))


(deftest projections-keep-the-earliest-reader-in-place
  (let [[owner physical edge local-field shared] (repeatedly 5 random-uuid)
        root [owner []]
        local {:address [root [local-field]]}
        extra {:address [[owner [edge]] [shared]]}
        graph {:scopes {[] {:remaining-contract {:fields [{:id physical} {:id shared} {:id local-field}]}}}
               :dependencies [{:from [root [shared]] :to [owner [edge]]}]}
        order #(#'surface/public-field-order % [local] [extra])]
    (is (= [extra local] (order graph)))
    (let [callback (assoc local :type [:fn {:arg :text} :text])]
      (is (= [callback extra] (#'surface/public-field-order graph [callback] [extra]))))
    (is (= [local extra] (order (assoc graph :projections [{:source (:address local) :from [root [physical]]}]))))
    (is (= [local extra] (order (dissoc graph :dependencies))))
    (is (= [local extra] (order (assoc graph :projections [{:source (:address local) :from (:address extra)}]))))))


(deftest generated-list-exports-follow-operand-reads-through-aliases
  (let [[owner list-edge item-edge items first-slot second-slot physical alias-id path method handler]
        (repeatedly 11 random-uuid)
        root [owner []]
        list-scope [owner [list-edge]]
        child [owner [list-edge item-edge]]
        path-field {:name :path :address [root [path]]}
        method-field {:name :method :address [root [method]]}
        handler-field {:name :handler :address [child [handler]]}
        graph {:scopes {[] {:remaining-contract {:fields [{:id items} {:id method} {:id path}]}}
                        [list-edge] {:signature-source {:generated-list {:owner-id owner}}
                                     :remaining-contract {:fields [{:id first-slot} {:id second-slot}]}}
                        [list-edge item-edge] {:remaining-contract {:fields [{:id physical} {:id handler} {:id alias-id}]}}}
               :dependencies [{:from [root [items]] :to list-scope} {:from [list-scope [second-slot]] :to child}]
               :projections [{:source (:address path-field) :from [list-scope [first-slot]]}
                             {:source [child [alias-id]] :from [child [physical]]}
                             {:source (:address method-field) :from [child [alias-id]]}]}
        order #(#'surface/public-field-order % [method-field path-field] [handler-field])]
    (is (= [path-field method-field handler-field] (order graph)))
    (is (= [method-field path-field handler-field]
           (order (update-in graph [:scopes [list-edge]] dissoc :signature-source))))
    (is (nil? (#'surface/list-input-order (update graph :projections rest) [method-field path-field handler-field])))
    (is (nil? (#'surface/list-input-order (assoc-in graph [:projections 2 :source] [child [physical]])
                                          [method-field path-field handler-field])))))


(deftest projected-declarations-follow-first-use-without-changing-addresses
  (let [[owner physical argument callback edge nested] (repeatedly 6 random-uuid)
        root [owner []]
        child [owner [edge]]
        arg {:address [root [argument]] :kind :input-field :name :arg}
        handler {:address [root [callback]] :kind :input-field :name :handler :type [:fn {:arg :text} :text]}
        projection {:from [root [physical]] :source (:address handler)}
        graph {:fn-id owner :scopes {[] {:remaining-contract {:fields (mapv #(hash-map :id %) [physical argument callback])}}}
               :projections [projection]}
        order #(#'surface/declared-input-order % [arg handler])
        via (-> graph
                (assoc :dependencies [{:from [root [physical]] :to child}])
                (assoc-in [:scopes [edge] :remaining-contract :fields] [{:id nested}])
                (assoc-in [:projections 0 :from] [child [nested]]))]
    (is (= [handler arg] (order graph)))
    (is (= [handler arg] (order via)))
    (testing "a deferred callback cannot move its capture before a caller argument"
      (is (= [arg handler] (order (assoc via :closures {[root [physical]] {}})))))
    (testing "callback inputs used together keep their order inside the deferred body"
      (let [other (assoc arg :type (:type handler))]
        (is (= [handler other] (#'surface/declared-input-order
                                (assoc via :closures {[root [physical]] {}}) [other handler])))))
    (is (nil? (order (update via :projections conj {:from [child [argument]] :source [root [physical]]}))))
    (is (nil? (order (update-in graph [:scopes [] :remaining-contract :fields] #(filterv (fn [x] (not= argument (:id x))) %)))))
    (is (nil? (order (dissoc graph :projections))))))


(deftest inspector-uses-projected-argument-order-and-original-bind-paths
  (let [[owner input first-slot argument alias-id writer] (repeatedly 6 random-uuid)
        text (:text (ids/primitive-fn-ids))
        ids [first-slot argument alias-id]
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id input}}
               :members {input (mapv (fn [id position] {:slot-id id :position position}) ids (range))}
               :fields (into {} (map (fn [id label] [id {:id id :name label :required true :type-fn-id text}])
                                     ids ["first" "argument" "source"]))
               :bindings {writer {:id writer :fn-id owner :scope-path [] :target-path [first-slot]
                                  :expression-kind "projection" :projection-scope-path [] :projection-path [alias-id]}}})
        graph (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding})
        public (:public-input graph)
        fields (:fields (structured/project-analysis graph true))
        bound (surface/bind-input ctx public {:source "A" :argument "B"} options)]
    (is (= [:source :argument] (mapv :name fields)))
    (is (= [[:source] [:argument]] (mapv :bind-path fields) (mapv :rename-path fields)))
    (is (= "A" (get-in bound [[[owner []] [alias-id]] :expression :value])))
    (is (= "B" (get-in bound [[[owner []] [argument]] :expression :value])))))


(deftest shared-results-keep-their-producer-after-earlier-inputs
  (let [[owner read-result read-local producer edge local-id first-id second-id alias-id] (repeatedly 9 random-uuid)
        root [owner []]
        child [owner [edge]]
        field (fn [scope id] {:kind :input-field :address [scope [id]]})
        local (field root local-id)
        exported (field child alias-id)
        other (field child second-id)
        slots (fn [ids] {:remaining-contract {:fields (mapv #(hash-map :id %) ids)}})
        graph {:fn-id owner
               :scopes {[] (slots [read-result read-local producer local-id])
                        [edge] (slots [first-id second-id alias-id])}
               :dependencies [{:from [root [producer]] :to child}]
               :projections [{:from [root [read-result]] :source [root [producer]]}
                             {:from [root [read-local]] :source (:address local)}
                             {:from [child [first-id]] :source (:address exported)}]}
        order #(#'surface/public-field-order % [local] [other exported])]
    (is (= [local exported other] (order graph)))
    (is (= [exported other local] (order (update graph :projections #(vec (remove (comp #{(:address local)} :source) %))))))
    (is (nil? (#'surface/declared-input-order graph [local exported (field child (random-uuid))])))
    (is (nil? (#'surface/declared-input-order graph [local (assoc other :kind :reference-inputs)])))))


(deftest record-parent-fields-stay-in-declaration-order-after-partial-binding
  (let [[owner parent input sink a b c projection value] (repeatedly 9 random-uuid)
        text (:text (ids/primitive-fn-ids))
        columns [a b c]
        members (mapv (fn [slot n] {:slot-id slot :position n}) columns (range))
        rows {:fns {parent {:id parent} owner {:id owner :parent-ids [parent] :input-type-fn-id input}}
              :members {parent (vec (reverse members)) input (into [{:slot-id sink :position 0}] members)}
              :fields (into {} (map (fn [id label] [id {:id id :name label :required true :type-fn-id text}])
                                    [sink a b c] ["sink" "a" "b" "c"]))
              :bindings {projection {:id projection :fn-id owner :scope-path [] :target-path [a]
                                     :expression-kind "projection" :projection-scope-path [] :projection-path [c]}
                         value {:id value :fn-id owner :scope-path [] :target-path [sink]
                                :expression-kind "value" :value-present true :value "fixed"}}}
        ctx (context/build-context rows)
        graph (analysis/analyze-effective-input ctx owner {:check-expression check/check-input-binding})
        fields (:fields (structured/project-analysis graph true))
        bound (surface/bind-input ctx (:public-input graph) {:b "B" :c "C"} options)]
    (is (= [:b :c] (mapv :name fields)))
    (is (= [[:b] [:c]] (mapv :bind-path fields) (mapv :rename-path fields)))
    (is (= "B" (get-in bound [[[owner []] [b]] :expression :value])))
    (is (= "C" (get-in bound [[[owner []] [c]] :expression :value])))))


(deftest declared-default-alias-precedes-the-inherited-control
  (let [[owner local-field parent] (repeatedly 3 random-uuid)
        field (fn [id]
                {:kind :input-field :address [[owner []] [id]]
                 :type [:union :null [:map :keyword :any]] :required false :required-now? false})
        ctx {:fields {local-field {:source-slot-id parent}}}
        graph {:fn-id owner :scopes {[] {:remaining-contract
                                         {:fields [{:id parent :default-source (:address (field local-field))} {:id local-field}]}}}}
        order (fn [c fields] (#'surface/alias-default-order c graph fields))
        fields [(field parent) (field local-field)]]
    (is (= (reverse fields) (order ctx fields)))
    (is (= (reverse fields) (order ctx (reverse fields))))
    (is (= (reverse fields) (order ctx (update fields 0 assoc :required true :required-now? true))))
    (is (nil? (order ctx (assoc-in fields [1 :required-now?] true))))
    (is (nil? (order ctx (assoc-in fields [1 :type] :any))))
    (is (nil? (order {} fields)))
    (is (nil? (order ctx (conj fields (field (random-uuid))))))
    (is (nil? (order ctx (assoc-in fields [1 :kind] :reference-inputs))))))


(deftest nested-forwarding-preserves-the-declared-order-without-renaming
  (let [[owner first-id second-id child a b] (repeatedly 6 random-uuid)
        root [owner []]
        scope [owner [child]]
        fields [{:kind :input-field :address [root [first-id]] :name :parsed}
                {:kind :input-field :address [root [second-id]] :name :resolved}]
        ctx {:fields {first-id {:name "parsed"} a {:name "parsed"} second-id {:name "resolved"} b {:name "resolved"}}}
        graph {:fn-id owner :projections [{:from [scope [b]] :source [root [second-id]]}
                                          {:from [scope [a]] :source [root [first-id]]}]}
        check #(#'surface/forwarded-inputs? %1 %2 fields)]
    (is (check ctx graph))
    (is (not (check (assoc-in ctx [:fields a :name] "alias") graph)))
    (is (not (check (assoc-in ctx [:fields second-id :source-slot-id] a) graph)))
    (let [args (mapv #(assoc %1 :required %2) fields [true false])
          inherited #(assoc-in ctx [:fields first-id :source-slot-id] %)]
      (is (#'surface/forwarded-inputs? (inherited (random-uuid)) graph args))
      (is (not (#'surface/forwarded-inputs? (inherited second-id) graph args)))
      (is (not (#'surface/forwarded-inputs? (inherited (random-uuid)) graph (vec (reverse args))))))
    (is (not (check ctx (update graph :projections pop))))
    (is (not (check ctx (assoc-in graph [:projections 1 :from] [root [a]]))))))


(deftest direct-argument-precedes-a-shared-capture-in-the-same-child
  (let [[owner arg state source edge inner a b] (repeatedly 8 random-uuid)
        root [owner []]
        fields [{:kind :input-field :address [root [arg]] :name :item}
                {:kind :input-field :address [root [state]] :name :context}]
        ctx {:fields {arg {:source-slot-id source} a {:name "context"} b {:name "context"}}}
        reads [{:from [[owner [edge]] [source]] :source [root [arg]]}
               {:from [[owner [inner]] [a]] :source [root [state]]}
               {:from [[owner [edge inner]] [b]] :source [root [state]]}]
        check #(#'surface/shared-capture? ctx {:fn-id owner :projections %} fields)]
    (is (check reads))
    (is (not (check (pop reads))))
    (is (not (check (assoc-in reads [2 :from 0 1] [inner edge]))))
    (is (not (check (assoc-in reads [0 :from 1] [b]))))))


(deftest direct-exports-precede-inherited-calls
  (let [[owner parent direct inherited] (repeatedly 4 random-uuid)
        field (fn [edge] {:address [[owner [edge]] [(random-uuid)]] :kind :input-field})
        a (field direct)
        b (field direct)
        c (field inherited)
        graph {:fn-id owner :scopes {[] {:declaration-order [parent owner]
                                         :bindings {:a {:binding-id direct :origin-fn-id owner}
                                                    :b {:binding-id inherited :origin-fn-id parent}}}}}
        order #(#'surface/public-field-order % [] [c a b])]
    (is (= [a b c] (order graph)))
    (is (= [c a b] (order (update-in graph [:scopes [] :bindings] dissoc :b))))
    (is (= [c a b] (order (assoc-in graph [:scopes [] :bindings :b :origin-fn-id] owner))))
    (is (= [c a b] (order (assoc-in graph [:scopes [] :declaration-order] [parent]))))))


(deftest inherited-call-consuming-a-child-result-keeps-its-position
  (let [[owner parent direct inherited slot] (repeatedly 5 random-uuid)
        field (fn [edge] {:address [[owner [edge]] [(random-uuid)]] :kind :input-field})
        child (field direct)
        outer (field inherited)
        source [[owner []] [slot]]
        graph {:fn-id owner :scopes {[] {:declaration-order [parent owner]
                                         :bindings {source {:binding-id direct :origin-fn-id owner}
                                                    :b {:binding-id inherited :origin-fn-id parent}}}}}
        order #(#'surface/exported-call-order (assoc graph :projections [%]) [outer child])]
    (is (nil? (order {:from (:address outer) :source source})))
    (is (= [child outer] (order {:from (:address child) :source source})))
    (is (= [child outer] (order {:from (:address outer) :source [[owner []] [(random-uuid)]]})))))


(deftest a-single-forwarded-input-keeps-its-exports-before-the-inherited-call
  (let [[owner parent direct inherited field other] (repeatedly 6 random-uuid)
        source [[owner []] [field]]
        sibling [[owner []] [other]]
        outer {:address [[owner [inherited]] [(random-uuid)]] :kind :input-field}
        child {:address [[owner [direct]] [(random-uuid)]] :kind :input-field}
        graph {:fn-id owner :scopes {[] {:declaration-order [parent owner]
                                         :bindings {source {:binding-id direct :origin-fn-id owner}
                                                    sibling {:binding-id (random-uuid) :origin-fn-id owner}
                                                    :outer {:binding-id inherited :origin-fn-id parent}}}}}
        pass {:from [[owner [inherited (random-uuid)]] [field]] :source source}
        consume {:from (:address outer) :source source}
        order #(#'surface/exported-call-order (assoc graph :projections %) [outer child])]
    (is (= [child outer] (order [pass consume])))
    (let [required (assoc outer :required-now? true :type [:fn {:arg :text} :text])
          coupled (assoc graph :projections [pass consume])]
      (is (nil? (#'surface/exported-call-order coupled [required child])))
      (is (= [child required] (#'surface/exported-call-order graph [required child]))))
    (is (nil? (order [consume])))
    (is (nil? (order [pass (assoc consume :source sibling)])))))


(deftest shared-operands-use-the-unique-complete-declaration
  (let [[owner left right nested x y z] (repeatedly 7 random-uuid)
        field (fn [edge slot] {:kind :input-field :address [[owner [edge]] [slot]]})
        a (field left x)
        b (field left y)
        c (field right z)
        forward {:from [[owner [right nested]] [y]] :source (:address b)}
        back {:from [[owner [left]] [z]] :source (:address c)}
        graph {:fn-id owner :projections [forward back]
               :scopes {[left] {:remaining-contract {:fields (mapv #(hash-map :id %) [x y z])}}}}
        order #(#'surface/shared-call-order % [b c a])]
    (is (= [a b c] (order graph)))
    (doseq [links [[forward] [back] [forward (assoc-in back [:from 1] [x])]
                   [forward (assoc-in back [:from 0 0] (random-uuid))]
                   [back (assoc-in forward [:from 0 1] [right]) {:from [[owner [right]] [x]] :source (:address a)}]]]
      (is (nil? (order (assoc graph :projections links)))))
    (is (nil? (order (assoc-in graph [:scopes [left] :remaining-contract :fields] [{:id x} {:id y}]))))))


(deftest direct-field-precedes-a-nested-inherited-capture
  (let [[owner parent source captured field call inherited inner] (repeatedly 8 random-uuid)
        root [owner []]
        capture {:kind :input-field :address [root [captured]]}
        argument {:kind :input-field :address [root [field]]}
        ctx {:fields {captured {:source-slot-id source :name "label"} source {:name "default"} field {}}}
        graph {:fn-id owner :scopes {[] {:bindings {:local {:binding-id call :origin-fn-id owner}
                                                    :base {:binding-id inherited :origin-fn-id parent}}}}
               :projections [{:source (:address capture) :from [[owner [inherited inner]] [source]]}
                             {:source (:address argument) :from [[owner [call]] [field]]}]}
        order #(#'surface/direct-argument-order ctx % [capture argument])]
    (is (= [argument capture] (order graph)))
    (is (nil? (#'surface/direct-argument-order
               (assoc-in ctx [:fields source :name] "label") graph [capture argument])))
    (is (nil? (order (assoc-in graph [:projections 0 :from 1] [source field]))))
    (is (nil? (order (assoc-in graph [:scopes [] :bindings :base :origin-fn-id] owner))))
    (is (nil? (order (assoc-in graph [:projections 0 :from 0 1] [inherited]))))
    (is (nil? (order (assoc-in graph [:projections 1 :from 1] [source]))))
    (is (nil? (order (update graph :projections conj (first (:projections graph))))))))


(deftest shared-local-lookup-input-precedes-an-inherited-call
  (let [[owner parent inherited left right] (repeatedly 5 random-uuid)
        field (fn [k required] {:name k :kind :input-field :address [[owner []] [(random-uuid)]] :required-now? required})
        source (field :source true)
        argument (field :input false)
        fallback (field :default false)
        route (fn [f edge] {:source (:address f) :from [[owner [edge]] [(random-uuid)]]})
        lookup {:signature-source {:root-entry {:name :get :lookup-mode :key}}}
        graph {:fn-id owner
               :scopes {[] {:bindings (zipmap (range) (map (fn [edge origin] {:binding-id edge :origin-fn-id origin})
                                                           [inherited left right] [parent owner owner]))}
                        [left] lookup [right] lookup}
               :projections [(route source inherited) (route argument left) (route argument right)
                             (route fallback left) (route fallback right)]}
        order #(#'surface/local-lookup-order % [source argument fallback])]
    (is (= [argument source fallback] (order graph)))
    (is (nil? (order (update graph :projections pop))))
    (is (nil? (order (assoc-in graph [:scopes [left]] {}))))
    (is (nil? (order (assoc-in graph [:scopes [] :bindings 0 :origin-fn-id] owner))))))


(deftest direct-handler-and-argument-precede-shared-optional-reads
  (let [[owner handler request fallback call other] (repeatedly 6 random-uuid)
        field (fn [id label] {:kind :input-field :address [[owner []] [id]] :name label})
        fields [(assoc (field handler :handler) :type [:fn {:request :text} :text])
                (field request :request) (assoc (field fallback :fallback) :required-now? false)]
        ctx {:fields {handler {:name "handler" :source-slot-id (random-uuid)}
                      request {:name "request" :source-slot-id (random-uuid)}
                      fallback {:name "fallback"}}}
        relay (fn [via id] {:from [[owner via] [id]] :source [[owner []] [id]]})
        routes [(relay [other] fallback) (relay [other] request) (relay [call] handler) (relay [call] request)]
        check #(#'surface/forwarded-inputs? ctx {:fn-id owner :projections %1} %2)]
    (is (check routes fields))
    (is (not (check (pop routes) fields)))
    (is (not (check (conj routes (relay [other] handler)) fields)))
    (is (not (check routes (assoc-in fields [0 :type] :text))))
    (is (not (check routes (assoc-in fields [2 :required-now?] true))))))


(deftest complete-nested-call-keeps-its-declared-handler-first
  (let [[owner handler argument child] (repeatedly 4 random-uuid)
        root [owner []]
        scope [owner [child]]
        h [scope [handler]]
        a [root [argument]]
        inputs {h {:type [:fn {:request :text} :text] :name :handler :required-now? true}
                a {:type :text :name :request :required-now? true}}
        links {[scope [argument]] a}
        ports [{:id handler :name :handler} {:id argument :name :request}]
        order #(#'surface/forwarded-call-addresses %1 %2 scope %3)]
    (is (= [h a] (order inputs links ports)))
    (is (nil? (order inputs {} ports)))
    (is (nil? (order inputs (assoc links a [scope [argument]]) ports)))
    (is (nil? (order inputs links (assoc-in ports [1 :name] :other))))
    (is (nil? (order (assoc-in inputs [h :required-now?] false) links ports)))))


(deftest computed-override-follows-fallback-arguments
  (let [source [[:owner []] [:effective]]
        override {:address [[:owner []] [:type]] :required-now? false}
        request {:address [[:owner [:read]] [:request]]}
        graph {:scopes {[] {:remaining-contract {:fields [{:id :type :default-source source}]}
                            :bindings {source {:binding-id :compute :expression {:kind :ref}
                                               :reference {:mode :value}}}}}}
        order #(#'surface/computed-override-order % [override request])]
    (is (= [override request] (order graph)))
    (is (= [request override]
           (order (assoc graph :projections [{:source (:address request) :from [[:owner [:compute :parse]] [:body]]}]))))
    (is (= [override request]
           (order (assoc graph :projections [{:source (:address request) :from [[:owner [:other]] [:body]]}]))))))
