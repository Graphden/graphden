(ns graphden.input.capture-parameter-readers-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.recursion-abi :as recursion]
    [graphden.packages.records.ids :as ids]))


(defn- fixture
  []
  (let [[owner target root input body callable edge] (repeatedly 7 random-uuid)
        primitives (ids/primitive-fn-ids)
        helpers (vec (repeatedly 2 #(zipmap [:fn :input :result :x :y :edge] (repeatedly 6 random-uuid))))
        initial {:fns {owner {:input-type-fn-id root}
                       target {:input-type-fn-id input :lambda-params [:x :y]}}
                 :type-bodies {callable [:fn {:x :int :y :int} :text #{}]}
                 :signatures {target {:return :text :effects #{}}}
                 :members {root [{:slot-id body :position 0}] input []}
                 :fields {body {:id body :name "body" :required true :type-fn-id callable}}
                 :bindings {edge {:id edge :fn-id owner :scope-path [] :target-path [body]
                                  :expression-kind "ref" :ref-fn-id target}}}
        data (reduce (fn [data [position helper]]
                       (let [{helper-id :fn helper-input :input result :result x :x y :y helper-edge :edge} helper]
                         (-> data
                             (assoc-in [:fns helper-id] {:input-type-fn-id helper-input})
                             (assoc-in [:signatures helper-id] {:args {:x :int :y :int} :return :text :effects #{}})
                             (update-in [:members input] conj {:slot-id result :position position})
                             (assoc-in [:members helper-input] [{:slot-id x :position 0} {:slot-id y :position 1}])
                             (assoc-in [:fields result] {:id result :name (str "result" position) :required true :type-fn-id (:text primitives)})
                             (assoc-in [:fields x] {:id x :name "x" :required true :type-fn-id (:int primitives)})
                             (assoc-in [:fields y] {:id y :name "y" :required true :type-fn-id (:int primitives)})
                             (assoc-in [:bindings helper-edge] {:id helper-edge :fn-id target :scope-path [] :target-path [result]
                                                                :expression-kind "ref" :ref-fn-id helper-id}))))
                     initial (map-indexed vector helpers))]
    {:owner owner :body body :edge edge :helpers helpers :context (context/build-context data)}))


(deftest explicit-map-parameters-supply-every-independent-reader
  (let [{:keys [owner body edge helpers context]} (fixture)
        graph (analysis/analyze-effective-input context owner)
        closure (get-in graph [:closures [[owner []] [body]]])
        expected (set (for [helper helpers parameter [:x :y]]
                        {:target [[owner [edge (:edge helper)]] [(get helper parameter)]]
                         :value-path [] :parameter parameter}))]
    (is (= [:x :y] (:parameters closure)))
    (is (= expected (set (:call-sites closure))))
    (is (= 4 (count (:call-sites closure))))
    (is (= [] (:captures closure)))
    (is (= [] (:required-addresses graph)))
    (is (= {} (get-in graph [:public-input :root :type])))
    (let [changed (assoc-in context [:fields (:x (second helpers)) :type-fn-id] (:text (ids/primitive-fn-ids)))
          error (try (analysis/analyze-effective-input changed owner) nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :invalid-lambda-params (:code error))))))


(deftest recursive-state-can-store-the-continuation-under-its-original-key
  (let [[owner state continuation] (repeatedly 3 random-uuid)
        scope [owner []]
        assoc-id (ids/fn-id "core.collections" :assoc)
        paths (into {} (map #(vector % [(ids/slot-id assoc-id %)])) [:map :key :value])
        map-type '[:union :null [:map a :any]]
        signature {:fn-id assoc-id :namespace "core.collections" :name :assoc :map-key-arg :key
                   :args {:map map-type :key :any :value :any} :return :any :effects #{}}
        project (fn [id]
                  {:expression {:kind :projection :scope scope :path [id]}
                   :reference {:mode :projection :source [scope [id]]}})
        key-address [scope (:key paths)]
        graph {:scopes {[] {:signature-source {:base-fn-id assoc-id :root-entry signature :argument-paths paths}
                            :bindings {[scope (:map paths)] (project state)
                                       [scope (:value paths)] (project continuation)
                                       key-address {:expression {:kind :value :value :recur}
                                                    :reference {:mode :literal}}}}}}
        allowed (fn [g] (recursion/reader? g [scope [continuation]] :self recursion/self-type))]
    (is (recursion/reader? graph [scope [state]] :input '[:union :null [:map a-fresh :any]]))
    (is (allowed graph))
    (is (not (allowed (assoc-in graph [:scopes [] :bindings key-address :expression :value] :replacement))))
    (is (not (allowed (assoc-in graph [:scopes [] :bindings [scope (:value paths)]] (project state)))))))


(deftest shared-recursive-input-must-reach-only-direct-state-readers
  (let [[owner state edge other] (repeatedly 4 random-uuid)
        root [owner []]
        address [root [state]]
        lookup (ids/fn-id "core.collections" :get)
        coll [(ids/slot-id lookup :coll)]
        key-field [(ids/slot-id lookup :key)]
        signature {:fn-id lookup :namespace "core.collections" :name :get :lookup-mode :key :effects #{} :return :any
                   :args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}}
        project (fn [scope]
                  {:expression {:kind :projection :scope scope :path [state]}
                   :reference {:mode :projection :source [scope [state]]}})
        add-reader (fn [g id]
                     (let [scope [owner [id]]
                           target [scope [state]]]
                       (-> g
                           (update :projections conj {:from target :source address :actual-type :any})
                           (assoc-in [:scopes [id]]
                                     {:signature-source {:base-fn-id lookup :argument-paths {:coll coll :key key-field} :root-entry signature}
                                      :bindings {target (project root)
                                                 [scope coll] (project scope)
                                                 [scope key-field] {:expression {:kind :value :value :pending}
                                                                    :reference {:mode :literal}}}}))))
        graph (reduce add-reader {:scopes {[] {:configured-contract {:fields [{:id state :name :input :type :any}]}}}
                                  :projections []} [edge other])
        allowed #(recursion/reader? % address :input :any)]
    (is (allowed graph))
    (is (not (allowed (assoc graph :projections []))))
    (is (not (allowed (assoc-in graph [:projections 1 :actual-type] :text))))
    (is (not (allowed (assoc-in graph [:scopes [other] :bindings [[owner [other]] coll]] (project root)))))
    (is (not (allowed (assoc-in graph [:scopes [] :bindings address] (project root)))))
    (is (not (recursion/reader? graph address :self recursion/self-type)))))


(deftest recursive-state-readers-check-the-key-even-on-installed-functions
  (let [lookup (ids/fn-id "core.collections" :get)
        coll [(ids/slot-id lookup :coll)]
        key-field [(ids/slot-id lookup :key)]
        signature {:fn-id lookup :namespace "core.collections" :name :get :lookup-mode :key :effects #{} :return :any
                   :args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}}]
    (doseq [owner [(ids/fn-id "storage.branches" :_branch-chain-cur-id)
                   (ids/fn-id "storage.branches" :_branch-chain-cur-chain)
                   (ids/fn-id "storage.branches" :_branch-chain-result)
                   (random-uuid)]]
      (let [scope [owner []]
            state (ids/slot-id owner :input)
            address [scope [state]]
            node {:fn-id owner :configured-contract {:fields [{:id state :name :input :type :any}]}
                  :signature-source {:base-fn-id lookup :argument-paths {:coll coll :key key-field} :root-entry signature}
                  :bindings {[scope coll] {:binding-id (ids/binding-id owner (first coll)) :origin-fn-id owner
                                           :expression {:kind :projection :scope scope :path [state]}
                                           :reference {:mode :projection :source address}}
                             [scope key-field] {:expression {:kind :value :value :cur} :reference {:mode :literal}}}}
            allowed #(recursion/reader? {:scopes {[] %}} address :input :any)]
        (is (allowed node))
        (is (not (allowed (update node :bindings dissoc [scope key-field]))))
        (is (not (allowed (assoc-in node [:bindings [scope key-field] :reference :mode] :ref))))))))
