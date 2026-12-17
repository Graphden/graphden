(ns graphden.input.selected-reads-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.map-positional-projections :as positional]
    [graphden.input.migration :as migration]
    [graphden.input.source-allocated-callbacks :as allocated]
    [graphden.input.source-callback-cells :as cells]
    [graphden.input.source-callback-instances :as instances]
    [graphden.input.source-use-paths :as use-paths]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(defn- native
  [module name args result]
  (let [id (ids/fn-id module name)]
    {:fn-id id :declaration-order [id]
     :signature-source {:base-fn-id id :root-entry {:fn-id id :namespace module :name name :args args :return result :effects #{}}
                        :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}}))


(defn- selected-case
  []
  (let [owner (random-uuid) source (random-uuid) other (random-uuid)
        [guard branch tested selected] (repeatedly 4 random-uuid)
        conditional (native "core.logic" :if '{:test :any :then a :else b} '[:union a b])
        predicate (native "core.logic" :is-a? {:value :any :type :keyword} :bool)
        selection (native "core.collections" :first '{:coll [:union :null [:list a]]} '[:union :null a])
        sink (native "core.strings" :str-to-keyword {:string [:union :null :text]} [:union :null :keyword])
        at (fn [path node key] [[owner path] (get-in node [:signature-source :argument-paths key])])
        value (fn [address id target]
                {:address address :binding-id id :expression {:kind :ref :fn-id (:fn-id target)}
                 :reference {:mode :value :actual-type '[:union :null a]}})
        projection (fn [address]
                     {:expression {:kind :projection :scope (first address) :path (second address)}
                      :reference {:mode :projection :source address :actual-type :any}})
        links [(value (at [] conditional :test) guard predicate) (value (at [] conditional :then) branch sink)
               (value (at [guard] predicate :value) tested selection)
               (assoc (value (at [branch] sink :string) selected selection) :expected-type [:union :null :text])]
        roots {[] (assoc conditional :configured-contract {:fields [{:id source :type :any} {:id other :type :any}]})
               [guard] predicate [branch] sink [guard tested] selection [branch selected] selection}
        graph (reduce (fn [g {[[root path] :as address] :address :keys [binding-id expression] :as b}]
                        (-> g (assoc-in [:scopes path :bindings address] b)
                            (update :dependencies conj {:from address :to [root (conj path binding-id)] :mode :value
                                                        :binding-id binding-id :target-fn-id (:fn-id expression)})))
                      {:fn-id owner :scopes roots :dependencies []} links)
        source-address [[owner []] [source]]
        guard-type [:scopes [guard] :bindings (at [guard] predicate :type)]
        first-argument (fn [path] [:scopes path :bindings (at path selection :coll)])
        graph (-> graph (assoc-in guard-type {:expression {:kind :value :value :text} :reference {:mode :literal :actual-type :keyword}})
                  (assoc-in (first-argument [guard tested]) (projection source-address))
                  (assoc-in (first-argument [branch selected]) (projection source-address)))]
    {:graph graph :verify (fn [g] (conditional/selected-read-type g nil [branch] (get-in g [:scopes [branch] :bindings (:address (last links))])))
     :guard-type guard-type :selected (first-argument [branch selected])
     :selected-node [:scopes [branch selected] :signature-source :root-entry] :source source-address :other [[owner []] [other]]}))


(deftest a-type-tested-selection-keeps-a-heterogeneous-tail
  (let [{:keys [graph verify guard-type selected selected-node other]} (selected-case)
        touched (atom 0)
        input (lazy-seq (cons "tag" (lazy-seq (swap! touched inc) (list {:class "a"}))))]
    (is (= [:union :null :text] (verify graph)))
    (is (= "tag" (first ((validator/build [:union :null [:list :any]]) input))))
    (is (zero? @touched))
    (doseq [changed [(assoc-in graph (conj guard-type :expression :value) :int)
                     (assoc-in graph (conj selected :reference :source) other)
                     (-> graph (assoc-in (conj selected :reference :source) other)
                         (assoc-in (conj selected :expression :path) (second other)))
                     (assoc-in graph (conj selected :reference :actual-type) [:secret :any])
                     (assoc-in graph (conj selected-node :effects) #{:io})
                     (assoc-in graph [:dependencies 0 :target-fn-id] (random-uuid))
                     (assoc-in graph [:scopes [] :configured-contract :fields] [{:id (random-uuid) :type :any}])]]
      (is (nil? (verify changed))))))


(deftest a-vector-guard-requires-the-actual-read-to-share-the-memoized-input
  (let [[owner guard branch nested tested input-read source other] (repeatedly 8 random-uuid)
        conditional (native "core.logic" :if '{:test :any :then a :else b} '[:union a b])
        predicate (native "core.logic" :is-a? {:value :any :type :keyword} :bool)
        get-value (native "core.collections" :get
                          '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any)
        result-type [:union :text [:list :any]]
        producer (-> (native "fixture" :render {:target :text} result-type)
                     (assoc-in [:signature-source :root-entry :effects] #{:db})
                     (assoc :signature {:effects #{:db}}))
        at (fn [path node name] [[owner path] (get-in node [:signature-source :argument-paths name])])
        bound (fn [path name from id to]
                {:address (at path from name) :binding-id id :expression {:kind :ref :fn-id (:fn-id to)}
                 :reference {:mode :value :actual-type result-type}})
        destination (assoc (bound [branch nested] :coll get-value input-read producer)
                           :expected-type (get-in get-value [:signature-source :root-entry :args :coll]))
        bindings [(bound [] :test conditional guard predicate)
                  (bound [] :then conditional branch conditional)
                  (bound [branch] :then conditional nested get-value)
                  (bound [guard] :value predicate tested producer)
                  destination]
        nodes {[] conditional [guard] predicate [branch] conditional [branch nested] get-value
               [guard tested] producer [branch nested input-read] producer}
        graph (reduce (fn [g {[[root path] :as address] :address :keys [binding-id expression] :as binding}]
                        (-> g (assoc-in [:scopes path :bindings address] binding)
                            (update :dependencies conj {:from address :to [root (conj path binding-id)]
                                                        :mode :value :binding-id binding-id :target-fn-id (:fn-id expression)})))
                      {:fn-id owner :scopes nodes :dependencies []} bindings)
        guard-binding [:scopes [guard] :bindings (at [guard] predicate :type)]
        argument (fn [path] [:scopes path :bindings (at path producer :target)])
        projection (fn [field]
                     {:expected-type :text
                      :expression {:kind :projection :scope [owner []] :path [field]}
                      :reference {:mode :projection :source [[owner []] [field]] :actual-type :text}})
        graph (-> graph (assoc-in guard-binding {:expression {:kind :value :value :vector} :reference {:mode :literal}})
                  (assoc-in (argument [guard tested]) (projection source))
                  (assoc-in (argument [branch nested input-read]) (projection source)))
        verify #(conditional/selected-read-type % nil [branch nested] destination)]
    (is (= [:list :any] (verify graph)))
    (is (nil? (verify (assoc-in graph (argument [branch nested input-read]) (projection other)))))
    (is (nil? (verify (assoc-in graph (conj guard-binding :expression :value) :map))))
    (is (nil? (verify (assoc-in graph [:dependencies 2 :mode] :graph-callable))))
    (is (nil? (verify (assoc-in graph [:scopes [guard tested] :signature :effects] #{:db :time}))))))


(deftest a-private-callback-binder-cannot-change-another-argument-or-the-result
  (let [owner (random-uuid) id (ids/fn-id "test.native" :walk)
        callback '[:fn {:value v} v :any :unknown]
        base {:fn-id id :args {:f callback :tree :any} :return :any}
        prove (fn [entry]
                (#'instances/private-argument {:fn-id owner :scopes {[] {:signature-source {:base-fn-id id :root-entry entry}}}}
                                              owner :f {id entry}))]
    (is (= {:binder 'v :port callback} (prove base)))
    (is (nil? (prove (assoc base :return 'v))))
    (is (nil? (prove (assoc-in base [:args :tree] '[:list v]))))
    (is (nil? (prove (assoc-in base [:args :f] '[:fn {:value [:secret v]} v :any :unknown]))))
    (doseq [rule [:return-type-rule :slot-types-rule :nav-types-rule]]
      (is (nil? (prove (assoc base rule identity)))))
    (let [a [[owner []] [(ids/slot-id id :f)]]
          graph (fn [t] {:scopes {[] {:bindings {a {:expected-type [:fn {:value t} t :any :unknown]}}}}})]
      (is (nil? (#'instances/source-types (graph [:secret :int]) (graph :any) a {:binder 'v :port callback}))))))


(deftest an-inherited-reference-must-be-the-closest-original-writer
  (let [[parent child id slot target] (repeatedly 5 random-uuid)
        original {:id id :slot-id slot :fn-id parent :ref-fn-id target}
        graph {:fn-map {parent {:id parent} child {:id child :parent-ids [parent]}} :binding-by-fn-slot {[parent slot] original}}
        row {:id id :fn-id parent :ref-fn-id target :target-path [slot]}
        node {:fn-id child :declaration-order [parent child]}
        binding {:binding-id id :origin-fn-id parent :expression {:kind :ref :fn-id target}}
        prove (fn [g n b r] (#'use-paths/original-scoped-owner? {:source-origin-cells (delay {:complete? true :graph g})} n b r))]
    (is (prove graph node binding row))
    (is (not (prove (assoc-in graph [:binding-by-fn-slot [child slot]] (assoc original :id (random-uuid) :fn-id child)) node binding row)))
    (is (not (prove (assoc-in graph [:binding-by-fn-slot [parent slot] :ref-fn-id] (random-uuid)) node binding row)))
    (is (not (prove graph (assoc node :declaration-order [child]) binding row)))))


(deftest a-cached-positional-product-must-match-the-recomputed-row
  (let [[owner dependency id slot] (repeatedly 4 random-uuid)
        frozen {:context {:fns {owner {} dependency {}}}}
        row {:id id :fn-id dependency :target-path [slot]}
        result (assoc frozen :positional-projections [row])]
    (with-redefs [cells/install (fn [_ _ _ owners] (is (= #{dependency} owners)) result)]
      (is (= result (positional/completed-dependencies frozen {} {} {dependency {:rows [row]}} owner)))
      (is (= frozen (positional/completed-dependencies frozen {} {} {dependency {:rows [(assoc row :type-override-fn-id (random-uuid))]}} owner)))
      (is (= frozen (positional/completed-dependencies frozen {} {} {owner {:rows [row]}} owner))))))


(deftest a-hidden-nested-reader-keeps-the-exact-positional-cell
  (let [[owner caller declared invocation leaf canonical slot] (repeatedly 7 random-uuid)
        parent [caller] child [caller invocation] leaf-path [caller invocation leaf]
        source [[owner child] [canonical]] target [[owner leaf-path] [slot]]
        call-site {:target source :parameter :node :value-path []}
        old-site (assoc call-site :target target)
        closure {:call-sites [call-site]}
        projection {:binding-id (migration/derived-id :forwarded-field declared [invocation leaf] slot)
                    :origin-fn-id declared :reference {:mode :projection :source source}
                    :expression {:kind :projection :scope (first source) :path (second source)}}
        path [:scopes leaf-path :bindings target]
        graph {:scopes {parent {:declaration-order [declared owner]} leaf-path {:bindings {target projection}}}}
        prove (fn [g c s] (#'allocated/nested-source g c s))]
    (is (= {:site call-site :projection {:target target :source source :id (:binding-id projection) :origin declared}}
           (prove graph closure old-site)))
    (doseq [[g c s] [[graph {:call-sites []} old-site] [graph {:call-sites [call-site call-site]} old-site]
                     [graph closure (assoc old-site :parameter :other)]
                     [(assoc-in graph (conj path :binding-id) (random-uuid)) closure old-site]
                     [(assoc-in graph (conj path :reference :source) [[owner []] [canonical]]) closure old-site]
                     [(assoc-in graph [:scopes parent :declaration-order] [owner]) closure old-site]]]
      (is (nil? (prove g c s))))))
