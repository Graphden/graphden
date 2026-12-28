(ns graphden.input.conditional-reads-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.conditional-reads :as conditional]
    [graphden.input.list-builder :as lists]
    [graphden.input.signatures :as signatures]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(deftest a-refined-conditional-arm-keeps-its-positive-integer-validator
  (let [choice (ids/fn-id "core.logic" :if)
        root (random-uuid) callee (random-uuid) edge (random-uuid)
        outer [root []] inner [root [edge]]
        field-paths (into {} (for [k [:test :then :else]] [k [(ids/slot-id choice k)]]))
        target [outer (:else field-paths)]
        positive [:refine :int [:> 0]]
        native {:base-fn-id choice :argument-paths field-paths
                :root-entry {:fn-id choice :namespace "core.logic" :name :if :control-op :choose :args {:test :any :then 'a :else 'b}
                             :return [:union 'a 'b] :effects #{}}}
        scopes {outer native inner native}
        literals (into {} (for [[k v] [[:then 30] [:else 7]]]
                            [[inner (get field-paths k)] {:op :literal :value v :type :int}]))
        exprs (assoc literals target {:op :invoke :scope inner :binding-id edge :target-id callee :type positive})
        graph {:scopes {[] {:signature-source native
                            :configured-contract {:fields [{:id (first (:else field-paths)) :type positive}]}
                            :bindings {target {:binding-id edge :expression {:kind :ref :fn-id callee}
                                               :reference {:mode :value :actual-type :positive-int}}}}
                        [edge] {:fn-id callee :signature-source native :signature {:return :positive-int}
                                :bindings (into {} (for [[a {:keys [value]}] literals]
                                                     [a {:binding-id (random-uuid) :expression {:kind :value :value value}
                                                         :reference {:mode :literal :actual-type :int}}]))}}}
        read-type #(conditional/positive-branch-read-type %1 %2 %3 target positive)
        other [inner (:else field-paths)]]
    (is (= positive (read-type graph exprs scopes)))
    (is (nil? (read-type (assoc-in graph [:scopes [edge] :bindings other :expression :value] -7)
                         (assoc-in exprs [other :value] -7) scopes)))
    (is (nil? (read-type graph (assoc-in exprs [other :op] :invoke) scopes)))
    (is (nil? (read-type graph (assoc-in exprs [target :binding-id] (random-uuid)) scopes)))
    (is (nil? (read-type graph exprs (assoc-in scopes [inner :base-fn-id] (random-uuid)))))
    (is (nil? (read-type (assoc-in graph [:scopes [] :bindings target :expression :fn-id] (random-uuid)) exprs scopes)))))


(deftest disjunction-narrows-only-the-projection-tested-for-nil
  (let [root (random-uuid)
        or-id (ids/fn-id "core.logic" :or)
        nil-id (ids/fn-id "core.logic" :nil?)
        values (ids/slot-id or-id :values)
        {:keys [builder-id binding-id tail-id]} (lists/origin or-id values)
        guard-id (random-uuid)
        reader-id (random-uuid)
        guard-edge (random-uuid)
        reader-edge (random-uuid)
        path [binding-id reader-edge]
        branch [root path]
        source [[root []] [(random-uuid)]]
        input [branch [(random-uuid)]]
        nullable [:union :null :text]
        native (fn [id operation args]
                 {:base-fn-id id :root-entry {:fn-id id :namespace "core.logic" :name operation :args args :return :bool :effects #{}}
                  :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))})
        positions {:item-0 [(ids/slot-id builder-id :item-0)] :item-1 [(ids/slot-id builder-id :item-1)] :tail [tail-id]}
        implements {or-id (native or-id :or {:values [:list :any]})
                    guard-id (native nil-id :nil? '{:value a})
                    builder-id {:base-fn-id builder-id :generated-list {:owner-id or-id :operands [:item-0 :item-1]}
                                :argument-paths positions}}
        or-input [[root []] [values]]
        first-operand [[root [binding-id]] (:item-0 positions)]
        second-operand [[root [binding-id]] (:item-1 positions)]
        tail [[root [binding-id]] [tail-id]]
        nil-input [[root [binding-id guard-edge]] (get-in implements [guard-id :argument-paths :value])]
        value (fn [address id target]
                {:address address :binding-id id :expression {:kind :ref :fn-id target} :reference {:mode :value}})
        reference (fn [address id target]
                    {:from address :to [root (conj (second (first address)) id)] :binding-id id
                     :target-fn-id target :mode :value})
        projection (fn [[usage field] expected]
                     {:expected-type expected :expression {:kind :projection :scope usage :path field}
                      :reference {:mode :projection :source [usage field] :actual-type nullable}})
        graph {:fn-id root
               :scopes {[] {:fn-id or-id :declaration-order [or-id] :bindings {or-input (value or-input binding-id builder-id)}}
                        [binding-id] {:fn-id builder-id
                                      :bindings {first-operand (value first-operand guard-edge guard-id)
                                                 second-operand (value second-operand reader-edge reader-id)
                                                 tail {:expression {:kind :value :value []}
                                                       :reference {:mode :literal :actual-type [:list :never]}}}}
                        [binding-id guard-edge] {:fn-id guard-id :declaration-order [nil-id guard-id]
                                                 :bindings {nil-input (assoc (projection source nullable) :address nil-input)}}
                        path {:fn-id reader-id :bindings {input (projection source :text)}}}
               :dependencies [(reference or-input binding-id builder-id)
                              (reference first-operand guard-edge guard-id)
                              (reference second-operand reader-edge reader-id)]}
        proof #(conditional/disjunction-narrowing (conditional/install % path implements nil) input nullable)]
    (is (= {input :text} (proof graph)))
    (is (nil? (proof (assoc-in graph [:scopes path :bindings input]
                               (projection [[root []] [(random-uuid)]] :text)))))
    (is (nil? (proof (assoc-in graph [:scopes [binding-id] :bindings tail :reference :mode] :unresolved))))
    (is (nil? (proof (assoc-in graph [:scopes path :bindings input :reference :nil-when-absent?] true))))))


(deftest a-type-guard-can-reread-the-same-captured-database-cell
  (let [[root use-id call-id source-field argument-field] (repeatedly 5 random-uuid)
        const-id (ids/fn-id "core.logic" :const)
        outer [root []]
        inner [root [use-id]]
        source [outer [source-field]]
        input [inner [(ids/slot-id const-id :value)]]
        address [outer [argument-field]]
        binding {:address address :binding-id use-id
                 :expression {:kind :ref :fn-id call-id} :reference {:mode :value}}
        signature {:base-fn-id const-id :root-entry {:fn-id const-id :effects #{}}
                   :argument-paths {:value (second input)}}
        graph {:fn-id root
               :dependencies [{:from address :to inner :binding-id use-id :target-fn-id call-id :mode :value}]
               :scopes {[use-id] {:fn-id call-id
                                  :signature-source signature :signature {:effects #{:db}}
                                  :bindings {input {:expression {:kind :projection :scope outer :path (second source)}
                                                    :reference {:mode :projection :actual-type :text :source source}}}}}}
        proof #(#'conditional/pure-read %1 %2 {} [] binding)]
    (is (some? (proof #{:db} graph)))
    (is (nil? (proof #{} graph)))
    (is (nil? (proof #{:db} (assoc-in graph [:scopes [use-id] :signature-source :root-entry :effects] #{:db}))))
    (is (nil? (proof #{:db} (assoc-in graph [:scopes [use-id] :signature :effects] #{:db :io}))))
    (is (not= (proof #{:db} graph)
              (proof #{:db} (-> graph
                                (assoc-in [:scopes [use-id] :bindings input :expression :path] [argument-field])
                                (assoc-in [:scopes [use-id] :bindings input :reference :source] address)))))))


(deftest contains-narrows-a-nullable-map-only-in-the-guarded-branch
  (let [root (random-uuid)
        [test-edge branch-edge test-read branch-read] (repeatedly 4 random-uuid)
        [source left-alias right-alias] (mapv #(vector [root []] [%]) (repeatedly 3 random-uuid))
        conditional-id (ids/fn-id "core.logic" :if)
        predicate-id (ids/fn-id "core.collections" :contains?)
        const-id (ids/fn-id "core.logic" :const)
        dictionary [:map :keyword :any]
        nullable [:union :null dictionary]
        native (fn [module name args result]
                 (let [id (ids/fn-id module name)]
                   {:base-fn-id id
                    :root-entry {:fn-id id :namespace module :name name :args args :return result :effects #{}}
                    :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}))
        address (fn [path id field] [[root path] [(ids/slot-id id field)]])
        test-port (address [] conditional-id :test)
        then-port (address [] conditional-id :then)
        test-input (address [test-edge] predicate-id :coll)
        consumer-input [[root [branch-edge]] [(random-uuid)]]
        binding (fn [address edge target]
                  {:address address :binding-id edge :expression {:kind :ref :fn-id target}
                   :reference {:mode :value :actual-type nullable}})
        reference (fn [{:keys [address binding-id expression]}]
                    {:from address :to [root (conj (get-in address [0 1]) binding-id)] :binding-id binding-id
                     :target-fn-id (:fn-id expression) :mode :value})
        test-binding (binding test-port test-edge predicate-id)
        then-binding (binding then-port branch-edge (random-uuid))
        guard-read (binding test-input test-read const-id)
        selected (assoc (binding consumer-input branch-read const-id) :expected-type dictionary)
        projection (fn [[scope path :as source]]
                     {:expression {:kind :projection :scope scope :path path}
                      :reference {:mode :projection :source source :actual-type nullable}})
        const-scope (fn [path input-alias]
                      {:fn-id const-id :signature {:effects #{:db}}
                       :signature-source (native "core.logic" :const '{:value a} 'a)
                       :bindings {(address path const-id :value) (projection input-alias)}})
        graph {:fn-id root
               :scopes {[] {:fn-id conditional-id :declaration-order [conditional-id]
                            :signature-source (assoc-in (native "core.logic" :if '{:test :any :then a :else b} '[:union a b]) [:root-entry :control-op] :choose)
                            :bindings {test-port test-binding then-port then-binding
                                       left-alias (projection source) right-alias (projection source)}}
                        [test-edge] {:fn-id predicate-id :declaration-order [predicate-id]
                                     :signature-source (native "core.collections" :contains?
                                                               '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any}
                                                               :bool)
                                     :bindings {test-input guard-read}}
                        [branch-edge] {:fn-id (get-in then-binding [:expression :fn-id])
                                       :bindings {consumer-input selected}}
                        [test-edge test-read] (const-scope [test-edge test-read] left-alias)
                        [branch-edge branch-read] (const-scope [branch-edge branch-read] right-alias)}
               :dependencies (mapv reference [test-binding then-binding guard-read selected])}
        proof #(conditional/selected-read-type % nil [branch-edge] selected)]
    (is (= dictionary (proof graph)))
    (is (nil? (proof (assoc-in graph [:scopes [] :bindings right-alias]
                               (projection [[root []] [(random-uuid)]])))))
    (is (nil? (proof (update-in graph [:scopes [] :bindings] dissoc then-port))))
    (is (nil? (proof (assoc-in graph [:scopes [test-edge test-read] :signature-source :root-entry :effects] #{:db}))))
    (is (nil? (proof (assoc-in graph [:scopes [] :bindings right-alias :reference :nil-when-absent?] true))))))


(defn- conditional-graph
  [build]
  (let [root (random-uuid)
        source [[root []] [(random-uuid)]]
        graph (atom {:fn-id root :scopes {} :dependencies []})
        literal (fn [value] {:expression {:kind :value :value value} :reference {:mode :literal}})
        read-cell (fn [[scope path :as address]]
                    {:expression {:kind :projection :scope scope :path path}
                     :reference {:mode :projection :source address :actual-type :any}})]
    (letfn [(call!
              [path id impl args]
              (swap! graph assoc-in [:scopes path] {:fn-id id :declaration-order [(:base-fn-id impl) id]
                                                    :signature-source impl})
              (doseq [[key operand] args]
                (let [address [[root path] (get-in impl [:argument-paths key])]
                      data (if (fn? operand)
                             (let [edge (random-uuid)
                                   child (conj path edge)
                                   target (operand child id (first (second address)) edge)]
                               (swap! graph update :dependencies conj
                                      {:from address :to [root child] :binding-id edge :target-fn-id target :mode :value})
                               {:binding-id edge :expression {:kind :ref :fn-id target} :reference {:mode :value}})
                             operand)]
                  (swap! graph assoc-in [:scopes path :bindings address] (assoc data :address address))))
              id)
            (native
              [name args]
              (fn [path & _]
                (let [[module fields result] (if (= name :get)
                                               ["core.collections" '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any]
                                               (@#'conditional/selector-contracts name))
                      base (ids/fn-id module name)
                      impl {:base-fn-id base :root-entry {:fn-id base :namespace module :name name :lookup-mode (when (= name :get) :key)
                                                          :args fields :return result :effects #{}}
                            :argument-paths (into {} (map #(vector % [(ids/slot-id base %)])) (keys fields))}]
                  (call! path (if (empty? path) root (random-uuid)) impl args))))
            (pair
              [a b]
              (fn [path owner field edge]
                (let [{:keys [builder-id tail-id]} (lists/origin owner field edge)]
                  (call! path builder-id
                         {:base-fn-id builder-id :generated-list {:owner-id owner :operands [:item-0 :item-1]}
                          :argument-paths {:item-0 [(random-uuid)] :item-1 [(random-uuid)] :tail [tail-id]}}
                         {:item-0 a :item-1 b :tail (literal [])}))))]
      (build root source native read-cell literal pair)
      @graph)))


(defn- refinement-graph
  [other threshold]
  (conditional-graph
    (fn [root source native read-cell literal pair]
      ((native :if {:then (read-cell source)
                    :test (native :and {:values (pair (native :is-a? {:type (literal :int) :value (read-cell source)})
                                                      (native :gt {:nums (pair (read-cell (if other [[root []] [other]] source))
                                                                               (literal threshold))}))})}) []))))


(deftest both-guards-must-test-the-returned-cell
  (let [expected [:refine :int [:> 0]]
        check (fn [graph alternative]
                (conditional/guarded-refinement graph [] (get-in graph [:scopes [] :signature-source]) expected
                                                {:bindings-info {:test {:type :bool} :else {:type alternative}}}))
        graph (refinement-graph nil 0)]
    (is (= expected (check graph :never)))
    (is (nil? (check graph :null)))
    (is (nil? (check (refinement-graph nil -1) :never)))
    (is (nil? (check (refinement-graph (random-uuid) 0) :never)))
    (is (nil? (check (update graph :dependencies pop) :never)))))


(deftest a-present-uuid-is-proved-only-below-the-tested-then-edge
  (let [choice (ids/fn-id "core.logic" :if)
        predicate (ids/fn-id "core.logic" :some?)
        [root test then nested reader] (repeatedly 5 random-uuid)
        path [then nested]
        nullable [:union :null :uuid]
        source [[root []] [(random-uuid)]]
        input [[root path] [(random-uuid)]]
        test-port [[root []] [(ids/slot-id choice :test)]]
        then-port [[root []] [(ids/slot-id choice :then)]]
        value-port [[root [test]] [(ids/slot-id predicate :value)]]
        native (fn [id op args result]
                 {:base-fn-id id :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
                  :root-entry {:fn-id id :namespace "core.logic" :name op :args args :return result :effects #{}}})
        implementations {root (native choice :if '{:test :any :then a :else b} '[:union a b])
                         predicate (native predicate :some? '{:value a} :bool)}
        projection (fn [at [scope fields :as origin]]
                     {:address at :expected-type :uuid :expression {:kind :projection :scope scope :path fields}
                      :reference {:mode :projection :source origin :actual-type nullable}})
        edge (fn [at id target] {:address at :binding-id id :expression {:kind :ref :fn-id target} :reference {:mode :value}})
        graph {:fn-id root
               :scopes {[] {:fn-id root :declaration-order [choice root]
                            :bindings {test-port (edge test-port test predicate) then-port (edge then-port then reader)}}
                        [test] {:fn-id predicate :declaration-order [predicate] :bindings {value-port (projection value-port source)}}
                        [then] {:fn-id reader}
                        path {:bindings {input (projection input source)}}}
               :dependencies [{:from test-port :to [root [test]] :binding-id test :target-fn-id predicate :mode :value}
                              {:from then-port :to [root [then]] :binding-id then :target-fn-id reader :mode :value}]}
        proof #(conditional/disjunction-narrowing (conditional/install % path implementations nil) input nullable)]
    (let [record {:reason :text}
          port [[root [test]] (second source)]
          guarded (-> graph
                      (assoc-in [:scopes [] :signature-source] (implementations root))
                      (assoc-in [:scopes [test] :signature-source] (implementations predicate))
                      (assoc-in [:scopes [test] :bindings value-port] (projection value-port port))
                      (assoc-in [:scopes [] :bindings source :reference] {:mode :value :actual-type [:union :null record]})
                      (assoc-in [:scopes path :bindings input :expected-type] record)
                      (assoc-in [:scopes path :bindings input :reference :actual-type] [:union :null record])
                      (assoc :input-routes [{:from port :source source}]))
          checked #(conditional/projected-read? % input record)]
      (is (checked guarded))
      (is (not (checked (assoc-in guarded [:input-routes 0 :source] input))))
      (is (not (checked (assoc-in guarded [:dependencies 0 :mode] :identity))))
      (is (not (checked (update-in guarded [:scopes [] :bindings] dissoc then-port)))))
    (let [forwarded #(get-in (conditional/install % path implementations nil)
                             [:scopes path :bindings input :disjunction-read-type])]
      (is (= :uuid (forwarded graph)))
      (is (nil? (forwarded (assoc-in graph [:dependencies 0 :mode] :identity))))
      (is (nil? (forwarded (assoc-in graph [:scopes path :bindings input :reference :actual-type] :any)))))
    (is (= {input :uuid} (proof graph)))
    (is (nil? (proof (assoc-in graph [:scopes [test] :bindings value-port]
                               (projection value-port [[root []] [(random-uuid)]])))))
    (is (nil? (proof (update-in graph [:scopes [] :bindings] dissoc then-port))))
    (is (nil? (proof (assoc-in graph [:dependencies 0 :mode] :identity))))
    (is (nil? (proof (assoc-in graph [:scopes path :bindings input :reference :nil-when-absent?] true))))))


(deftest lookup-requires-the-guarded-key-and-collection
  (let [proof (fn [key other? absent?]
                (let [graph (conditional-graph
                              (fn [root source native read-cell literal _]
                                ((native :if
                                         {:test (native :contains? {:key (literal :field) :coll (read-cell source)})
                                          :then (native :some?
                                                        {:value (native :get
                                                                        {:key (literal key)
                                                                         :default (literal nil)
                                                                         :coll (assoc-in (read-cell (if other? [[root []] [(random-uuid)]] source))
                                                                                         [:reference :nil-when-absent?] absent?)})})}) [])))
                      [path node] (first (filter #(= (ids/fn-id "core.logic" :some?) (first (:declaration-order (val %)))) (:scopes graph)))
                      selected (-> (first (vals (:bindings node)))
                                   (assoc :expected-type :text)
                                   (assoc-in [:reference :actual-type] [:union :null :text]))]
                  (conditional/selected-read-type graph nil path selected)))]
    (is (= :text (proof :field false nil)))
    (is (nil? (proof :different false nil)))
    (is (nil? (proof :field true nil)))
    (is (nil? (proof :field false true)))))


(deftest projected-type-expression-can-be-inferred-before-its-guarded-writer
  (let [[root test-edge then-edge tested read-edge producer consumer] (repeatedly 7 random-uuid)
        choice (ids/fn-id "core.logic" :if)
        some-id (ids/fn-id "core.logic" :some?)
        domain [:union :keyword :text [:list :any] [:map :keyword :any]]
        actual (conj domain :null)
        native (fn [id op args result]
                 {:base-fn-id id :root-entry {:fn-id id :namespace "core.logic" :name op :args args :return result :effects #{}}
                  :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))})
        read-ref (fn [path port edge target]
                   {:address [[root path] [port]] :binding-id edge :expression {:kind :ref :fn-id target}
                    :reference {:mode :value :actual-type :any}})
        test-ref (read-ref [] (ids/slot-id choice :test) test-edge some-id)
        then-ref (read-ref [] (ids/slot-id choice :then) then-edge consumer)
        guard (read-ref [test-edge] (ids/slot-id some-id :value) tested producer)
        selected (assoc (read-ref [then-edge] (random-uuid) read-edge producer) :expected-type domain)
        dependency (fn [{:keys [address binding-id expression]}]
                     {:from address :to [root (conj (get-in address [0 1]) binding-id)] :binding-id binding-id
                      :target-fn-id (:fn-id expression) :mode :value})
        call {:fn-id producer :signature {:return actual :effects #{}} :bindings {}}
        graph {:fn-id root
               ::conditional/implementations {choice (native choice :if '{:test :any :then a :else b} '[:union a b])
                                              some-id (native some-id :some? '{:value a} :bool)
                                              producer {:base-fn-id producer :argument-paths {}
                                                        :root-entry {:fn-id producer :effects #{}}}}
               :dependencies (mapv dependency [test-ref then-ref guard selected])
               :scopes {[] {:fn-id choice :declaration-order [choice]
                            :bindings {(:address test-ref) test-ref (:address then-ref) then-ref}}
                        [test-edge] {:fn-id some-id :declaration-order [some-id] :bindings {(:address guard) guard}}
                        [then-edge] {:fn-id consumer :bindings {(:address selected) selected}}
                        [test-edge tested] call [then-edge read-edge] call}}
        inferred #(:type (#'signatures/reference-fact % selected))]
    (is (= domain (inferred graph)))
    (is (= actual (inferred (update-in graph [:scopes [] :bindings] dissoc (:address test-ref)))))
    (is (= actual (inferred (assoc-in graph [::conditional/implementations producer :root-entry :effects] #{:db}))))
    (is (= actual (inferred (assoc-in graph [:dependencies 2 :target-fn-id] (random-uuid)))))))


(deftest nonempty-prefix-proves-only-the-tested-text-on-the-positive-arm
  (let [choice (ids/fn-id "core.logic" :if)
        predicate (ids/fn-id "core.strings" :str-starts-with?)
        [root test then reader] (repeatedly 4 random-uuid)
        source [[root []] [(random-uuid)]]
        input [[root [then]] [(random-uuid)]]
        test-port [[root []] [(ids/slot-id choice :test)]]
        then-port [[root []] [(ids/slot-id choice :then)]]
        string-port [[root [test]] [(ids/slot-id predicate :string)]]
        prefix [[root [test]] [(ids/slot-id predicate :prefix)]]
        native (fn [id module op args result]
                 {:base-fn-id id :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
                  :root-entry {:fn-id id :namespace module :name op :args args :return result :effects #{}}})
        implementations {root (assoc-in (native choice "core.logic" :if '{:test :any :then a :else b} '[:union a b]) [:root-entry :control-op] :choose)
                         predicate (native predicate "core.strings" :str-starts-with?
                                           {:string [:union :null :text] :prefix :text} :bool)}
        projection (fn [at [scope fields :as origin]]
                     {:address at :expected-type :text :expression {:kind :projection :scope scope :path fields}
                      :reference {:mode :projection :source origin :actual-type [:union :null :text]}})
        edge (fn [at id target] {:address at :binding-id id :expression {:kind :ref :fn-id target} :reference {:mode :value}})
        graph {:fn-id root
               :scopes {[] {:fn-id root :declaration-order [choice]
                            :bindings {test-port (edge test-port test predicate) then-port (edge then-port then reader)}}
                        [test] {:fn-id predicate :declaration-order [predicate]
                                :bindings {string-port (projection string-port source)
                                           prefix {:expression {:kind :value :value ":"} :reference {:mode :literal}}}}
                        [then] {:fn-id reader :bindings {input (projection input source)}}}
               :dependencies [{:from test-port :to [root [test]] :binding-id test :target-fn-id predicate :mode :value}
                              {:from then-port :to [root [then]] :binding-id then :target-fn-id reader :mode :value}]}
        proof #(get-in (conditional/install % [then] implementations nil)
                       [:scopes [then] :bindings input :disjunction-read-type])]
    (is (= :text (proof graph)))
    (is (nil? (proof (assoc-in graph [:scopes [test] :bindings prefix :expression :value] ""))))
    (is (nil? (proof (assoc-in graph [:dependencies 0 :mode] :identity))))
    (is (nil? (proof (assoc-in graph [:scopes [test] :bindings string-port]
                               (projection string-port [[root []] [(random-uuid)]])))))))


(deftest a-nullable-map-relay-needs-a-concrete-producer
  (let [[root edge field item value] (repeatedly 5 random-uuid)
        producer [[root []] [field]]
        relay [[root [edge]] [value]]
        reader [[root [edge item]] [value]]
        domain [:map :keyword :any]
        nullable [:union :null domain]
        forward (fn [[scope path :as source]]
                  {:expression {:kind :projection :scope scope :path path}
                   :expected-type nullable :reference {:mode :projection :source source :actual-type nullable}})
        graph {:fn-id root
               :scopes {[] {:bindings {producer {:reference {:mode :value :actual-type domain}}}}
                        [edge] {:bindings {relay (forward producer)}}
                        [edge item] {:bindings {reader (forward relay)}}}}
        check #(conditional/projected-read? % reader domain)]
    (is (check graph))
    (is (not (check (assoc-in graph [:scopes [] :bindings producer :reference :actual-type] nullable))))
    (is (not (check (assoc-in graph [:scopes [edge] :bindings relay :reference :nil-when-absent?] true))))
    (is (not (check (assoc-in graph [:scopes [] :bindings producer :reference :mode] :identity))))))


(def ^:private parsed-choice [:union {:ok :bool :error :text} {:root-id :uuid :expansions [:map :text :any]}])


(deftest a-record-union-retains-all-arms-at-the-checked-stage
  (let [owner (random-uuid)
        stage (random-uuid)
        scope [owner [(random-uuid)]]
        address [scope [(random-uuid)]]
        analysis {:fn-id owner :scopes {(second scope) {:fn-id stage}}}
        scopes {scope {:target-id stage}}
        expression {:op :read :type parsed-choice}
        read-type #(conditional/record-choice-read %1 {address %2} scopes address parsed-choice)
        check (validator/build (read-type analysis expression))]
    (doseq [v [{:root-id (random-uuid) :expansions {}} {:ok false :error "empty"}]]
      (is (= v (check v))))
    (doseq [v [{:ok false} {:root-id "bad" :expansions {}} nil]]
      (is (thrown? clojure.lang.ExceptionInfo (check v))))
    (is (= parsed-choice (read-type (assoc analysis :fn-id stage) expression)))
    (is (nil? (read-type (assoc-in analysis [:scopes (second scope) :fn-id] owner) expression)))
    (is (nil? (read-type analysis (assoc expression :type :any))))
    (is (nil? (read-type analysis (assoc expression :op :literal))))))


(deftest record-choices-check-invocation-results-and-projections
  (let [owner (random-uuid)
        scope [owner []]
        address [scope [(random-uuid)]]
        analysis {:fn-id owner :scopes {[] {:fn-id owner}}}
        domain [:union {:nodes [:list :jsonb] :edges [:list :jsonb]} (second parsed-choice) (last parsed-choice)]
        read-type #(conditional/record-choice-read analysis {address {:op %1 :type domain}} {scope {:target-id owner}} address %2)]
    (doseq [op [:invoke :read]]
      (let [check (validator/build (read-type op domain))]
        (is (= {:nodes [] :edges []} (check {:nodes [] :edges []})))
        (is (thrown? clojure.lang.ExceptionInfo (check {:nodes []})))
        (is (nil? (read-type op :any)))))
    (is (nil? (read-type :literal domain)))))
