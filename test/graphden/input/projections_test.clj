(ns graphden.input.projections-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.analysis :as analysis]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.projections :as projections]
    [graphden.packages.records.ids :as ids]
    [graphden.test-infra.lookup :as lookup-fixture]))


(deftest address-sort-retains-ties-and-computes-each-key-once
  (let [owner (random-uuid)
        path (vec (repeatedly 64 random-uuid))
        address [[owner path] [(random-uuid)]]
        records (mapv (fn [id] {:id id :address address :kind (mod id 3)}) (range 80))
        key-fn (juxt (comp context/address-sort-key :address) :kind)
        calls (atom 0)]
    (is (= (sort-by key-fn records)
           (context/sort-addressed #(do (swap! calls inc) (key-fn %)) records)))
    (is (= (count records) @calls))
    (is (= [] (context/sort-addressed key-fn nil)))))


(defn- fixture
  []
  (let [[owner root source target] (repeatedly 4 random-uuid)
        text (get (ids/primitive-fn-ids) :text)]
    {:owner owner :root root :source source :target target
     :context (context/build-context
                {:fns {owner {:input-type-fn-id root}}
                 :members {root [{:slot-id source :position 0} {:slot-id target :position 1}]}
                 :fields {source {:id source :name "source" :type-fn-id text :required false}
                          target {:id target :name "target" :type-fn-id text :required true}}})}))


(defn- projection
  [owner target source]
  {:id (random-uuid) :fn-id owner :scope-path [] :target-path [target]
   :expression-kind "projection" :projection-scope-path [] :projection-path [source]})


(deftest required-projection-exposes-an-optional-source-as-required-test
  (let [{:keys [owner source target context]} (fixture)
        row (projection owner target source)
        result (analysis/analyze-effective-input (assoc-in context [:bindings (:id row)] row) owner)]
    (is (= [[[owner []] [source]]] (:required-addresses result)))
    (is (true? (get-in result [:coverage :recursive-availability])))
    (is (= :text (get-in result [:scopes [] :bindings [[owner []] [target]] :reference :actual-type])))
    (is (false? (get-in result [:scopes [] :declared-contract :fields 0 :required])))))


(deftest projection-preserves-container-secret-markers-test
  (let [{:keys [owner root source target context]} (fixture)
        secret-text (random-uuid)
        row (projection owner target source)
        ctx (-> context (assoc-in [:type-bodies root] [:secret {:source :text :target [:secret :text]}])
                (assoc-in [:type-bodies secret-text] [:secret :text])
                (assoc-in [:fields target :type-fn-id] secret-text)
                (assoc-in [:bindings (:id row)] row))
        result (analysis/analyze-effective-input ctx owner)]
    (is (= [:secret :text]
           (get-in result [:scopes [] :bindings [[owner []] [target]] :reference :actual-type])))))


(deftest projection-cycles-cannot-hide-behind-occupied-fields-test
  (let [{:keys [owner source target context]} (fixture)
        a (projection owner target source)
        b (projection owner source target)
        ctx (assoc context :bindings {(:id a) a (:id b) b})
        error (try (analysis/analyze-effective-input ctx owner)
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (= :projection-cycle (:code (ex-data error))))))


(deftest outer-projection-keeps-its-source-owner-when-used-inside-a-reference-test
  (let [{:keys [owner source target context]} (fixture)
        [callee callee-input parameter edge] (repeatedly 4 random-uuid)
        overlay (assoc (projection owner parameter source) :scope-path [edge])
        ctx (-> context
                (assoc-in [:fns callee] {:input-type-fn-id callee-input})
                (assoc-in [:members callee-input] [{:slot-id parameter :position 0}])
                (assoc-in [:fields parameter] {:id parameter :name "parameter" :required true
                                               :type-fn-id (get (ids/primitive-fn-ids) :text)})
                (assoc-in [:signatures callee] {:return :text})
                (assoc :bindings {edge {:id edge :fn-id owner :scope-path [] :target-path [target]
                                        :expression-kind "ref" :ref-fn-id callee}
                                  (:id overlay) overlay}))
        result (analysis/analyze-effective-input ctx owner)]
    (is (= [[[owner []] [source]]] (:required-addresses result)))
    (is (= [[owner []] [source]]
           (get-in result [:scopes [edge] :bindings [[owner [edge]] [parameter]] :reference :source])))
    (let [cyclic (assoc-in ctx [:bindings (:id overlay) :projection-path] [target])
          error (try (analysis/analyze-effective-input cyclic owner)
                     (catch clojure.lang.ExceptionInfo e e))]
      (is (= :projection-cycle (:code (ex-data error)))))))


(deftest view-projection-obeys-the-frozen-marker-policy-test
  (doseq [hidden? [false true]]
    (let [id (random-uuid)
          ctx (context/build-context {:markers {:ui-view {:hide-result? hidden?}}})
          node {:type [:ui-view {:name :text}]
                :fields [{:id id :name :name :type :text :required true}]}]
      (context/call-with-types
        ctx
        (fn []
          (is (= (if hidden? [:ui-view :text] :text) (descriptor/read-type-at node [id])))
          (is (= [:ui-view {:name :text}] (:type node)))
          (is (= [:ui-view {:name :text}] (descriptor/read-type-at node []))))))))


(deftest a-direct-field-read-keeps-its-own-label-and-any-whole-record-label
  (let [method (random-uuid)
        token (random-uuid)
        shape {:method :text :token [:secret :text]}
        record {:type shape :fields [{:id method :name :method :type :text}
                                     {:id token :name :token :type [:secret :text]}]}]
    (is (= :text (descriptor/read-type-at record [method])))
    (is (= [:secret :text] (descriptor/read-type-at record [token])))
    (is (= shape (descriptor/read-type-at record [])))
    (is (= [:secret :text] (descriptor/read-type-at (assoc record :type [:secret shape]) [method])))))


(deftest only-an-exact-checked-sealed-literal-refines-its-projection-read
  (let [owner (random-uuid)
        slot (random-uuid)
        source [[owner []] [slot]]
        declared [:union :null [:map :keyword :any]]
        entry {:address source :binding-id (random-uuid)
               :expression {:kind :value :value nil}
               :reference {:mode :literal :actual-type :null}}
        graph {:scopes {[] {:bindings {source entry} :proofs {source {:status :checked}}}}}
        read-type (fn [model] (#'projections/source-read-type model source declared))]
    (is (= :null (read-type graph)))
    (doseq [changed [(update-in graph [:scopes [] :bindings] dissoc source)
                     (assoc-in graph [:scopes [] :bindings source :address] [[owner [(random-uuid)]] [slot]])
                     (update-in graph [:scopes [] :bindings source] dissoc :binding-id)
                     (assoc-in graph [:scopes [] :bindings source :expression] {:kind :projection :path [slot]})
                     (update-in graph [:scopes [] :bindings source :expression] dissoc :value)
                     (assoc-in graph [:scopes [] :bindings source :reference :mode] :resolved-value)
                     (assoc-in graph [:scopes [] :proofs source :status] :deferred)
                     (assoc-in graph [:scopes [] :bindings source :reference :actual-type] :text)]]
      (is (= declared (read-type changed))))))


(deftest a-null-literal-retains-its-type-through-a-nullable-relay
  (let [[owner field forwarded] (repeatedly 3 random-uuid)
        declared [:union :null :text]
        scope [owner []]
        source [scope [field]]
        target [scope [forwarded]]
        graph {:fn-id owner
               :scopes {[] {:configured-contract {:fields [{:id field :name :source :type declared}
                                                           {:id forwarded :name :forwarded :type declared}]}
                            :proofs {source {:status :checked}}
                            :bindings {source {:address source :binding-id (random-uuid)
                                               :expression {:kind :value :value nil}
                                               :reference {:mode :literal :actual-type :null}}
                                       target {:address target :binding-id (random-uuid)
                                               :expression {:kind :projection :scope scope :path [field]}
                                               :reference {:mode :projection :source source}}}}}}
        check (fn [model] (#'projections/source-read-type model target declared))]
    (is (= :null (check graph)))
    (is (= declared (check (assoc-in graph [:scopes [] :proofs source :status] :deferred))))
    (is (= declared (check (assoc-in graph [:scopes [] :bindings target :reference :presence-source] source))))
    (is (= declared (check (assoc-in graph [:scopes [] :bindings source :expression :value] "text"))))))


(deftest an-occupied-dictionary-forward-preserves-the-exact-producer-type
  (let [[owner target slot forwarded producer-id scope-id alias-id] (repeatedly 7 random-uuid)
        dictionary [:map :keyword :any]
        nullable [:union :null dictionary]
        upstream [[owner []] [slot]]
        source [[owner [scope-id]] [forwarded]]
        producer [producer-id]
        value-entry {:address upstream :binding-id producer-id :expression {:kind :ref :fn-id target}
                     :reference {:mode :value :actual-type dictionary}}
        relay {:address source :binding-id alias-id
               :expression {:kind :projection :scope (first upstream) :path [slot]}
               :reference {:mode :projection :source upstream :actual-type dictionary}}
        graph {:fn-id owner
               :dependencies [{:from upstream :to [owner producer] :mode :value :target-fn-id target}]
               :scopes {[] {:bindings {upstream value-entry}}
                        [scope-id] {:bindings {source relay}}
                        producer {:fn-id target :signature {:return dictionary}}}}
        check (fn [model] (#'projections/source-read-type model source nullable))]
    (let [field {:id slot :name :value :type dictionary}
          root (assoc-in graph [:scopes []] {:configured-contract {:type {:value dictionary} :fields [field]}})]
      (is (= dictionary (check root)))
      (is (= nullable (check (assoc-in root [:scopes [] :configured-contract :fields 0 :default] nil))))
      (is (= nullable (check (assoc-in root [:scopes [] :configured-contract :fields 0 :type] nullable))))
      (is (= nullable (check (assoc-in root [:scopes [scope-id] :bindings source :reference :nil-when-absent?] true)))))
    (is (= dictionary (check graph)))
    (doseq [changed [(update-in graph [:scopes [] :bindings] dissoc upstream)
                     (assoc-in graph [:scopes [] :bindings upstream :reference :actual-type] nullable)
                     (assoc-in graph [:scopes producer :signature :return] nullable)
                     (assoc-in graph [:scopes [scope-id] :bindings source :reference :nil-when-absent?] true)
                     (assoc-in graph [:scopes [scope-id] :bindings source :reference :presence-source] source)
                     (assoc-in graph [:scopes [scope-id] :bindings source :expression :path] [forwarded])
                     (assoc-in graph [:dependencies 0 :mode] :graph-callable)]]
      (is (= nullable (check changed))))))


(deftest only-an-outer-unary-callables-free-cell-lends-its-variable-to-a-branch-reader
  (let [[owner callback call-id branch-id port slot reader] (repeatedly 7 random-uuid)
        call [[owner []] [port]]
        source [[owner [call-id]] [slot]]
        path [call-id branch-id]
        target [[owner path] [reader]]
        at [:scopes path :bindings target]
        field {:name :key :id slot :type 'b :required true}
        edge {:from call :to (first source) :mode :graph-callable :binding-id call-id :target-fn-id callback}
        graph {:fn-id owner :dependencies [edge]
               :scopes {[] {:bindings {call {:binding-id call-id :expression {:kind :ref :fn-id callback}
                                             :expected-type '[:fn {:key b} b #{} :unknown]}}}
                        [call-id] {:fn-id callback :configured-contract {:fields [field]}}
                        path {:configured-contract {:fields [{:id reader :name :word :type :text}]}
                              :bindings {target {:expression {:kind :projection :scope (first source) :path [slot]}}}}}}
        proof #(get-in (projections/prepare % {}) (conj at :outer-parameter-binder))]
    (is (= 'b (proof graph)))
    (doseq [changed [(assoc-in graph [:dependencies 0 :mode] :value)
                     (assoc-in graph [:dependencies 0 :target-fn-id] (random-uuid))
                     (assoc-in graph [:scopes [] :bindings call :expression :fn-id] (random-uuid))
                     (assoc-in graph [:scopes [] :bindings call :expected-type] '[:fn {:other b} b #{} :unknown])
                     (assoc-in graph [:scopes [] :bindings call :expected-type] '[:fn {:key b :side :text} b #{} :unknown])
                     (assoc-in graph [:scopes [call-id] :bindings source] {:expression {:kind :value :value :other}})
                     (assoc-in graph [:scopes [call-id] :configured-contract :fields 0 :default] false)
                     (assoc-in graph [:scopes [call-id] :configured-contract :fields 0 :default-source] call)]]
      (is (nil? (proof changed))))))


(deftest a-concrete-nil-default-does-not-become-required-through-a-projection
  (let [[owner slot] (repeatedly 2 random-uuid)
        source [[owner []] [slot]]
        field {:default-source source}
        graph {:scopes {[] {:bindings {source {:reference {:mode :literal}
                                               :expression {:kind :value :value nil}}}}}}
        concrete? #(#'projections/concrete-default? % field)]
    (is (concrete? graph))
    (is (not (concrete? {})))
    (is (not (concrete? (assoc-in graph [:scopes [] :bindings source :reference :mode] :value))))
    (is (not (concrete? (assoc-in graph [:scopes [] :bindings source :expression :kind] :ref))))))


(deftest only-an-immediate-required-lookup-demands-its-record-source
  (let [[owner producer edge arg] (repeatedly 4 random-uuid)
        implementation (lookup-fixture/implementation :key)
        lookup (:base-fn-id implementation)
        coll (ids/slot-id lookup :coll)
        domain {:id :uuid}
        at [[owner []] [coll]]
        supplier [[owner [edge]] [arg]]
        entry {:binding-id edge :expression {:kind :ref :fn-id producer}
               :expected-type domain :reference {:mode :value :actual-type domain}}
        root {:signature-source implementation
              :configured-contract {:fields [{:id coll :required true}]}
              :bindings {at entry}}
        graph {:fn-id owner :scopes {[] root [edge] {:fn-id producer}}}
        check #(#'projections/required-record-lookup? % supplier domain)]
    (is (check graph))
    (doseq [changed [(assoc-in graph [:scopes [] :bindings at :binding-id] (random-uuid))
                     (assoc-in graph [:scopes [] :bindings at :reference :mode] :graph-callable)
                     (assoc-in graph [:scopes [] :bindings at :expected-type] :any)
                     (assoc-in graph [:scopes [] :configured-contract :fields 0 :required] false)
                     (assoc-in graph [:scopes [] :signature-source :root-entry :name] :if)
                     (assoc-in graph [:scopes [] :signature-source :argument-paths :coll] [(ids/slot-id lookup :default)])
                     (assoc-in graph [:scopes [edge] :fn-id] (random-uuid))]]
      (is (not (check changed))))
    (is (not (#'projections/required-record-lookup? graph [[owner [edge (random-uuid)]] [arg]] domain)))
    (is (not (#'projections/required-record-lookup? graph supplier [:union :null domain])))))


(deftest replaced-forwarding-is-local-to-the-use
  (let [[root owner edge other source target first-use second-use] (repeatedly 8 random-uuid)
        rows (mapv #(assoc (projection owner target source) :scope-path [%]) [first-use second-use])
        ctx {::analysis/read-declaration (fn [_] {:bindings rows})}
        address [[root [edge]] [source]]
        child (fn [id] [[edge id] {:bindings {[[root [edge id]] [target]] {:binding-id (random-uuid)}}}])
        node {:fn-id owner :configured-contract {:type {:source :text} :fields [{:id source :name :source}]}}
        impl {owner {:argument-paths {:arg [target]}}}
        graph {:required-addresses [address [[root [other]] [source]] [[root []] [source]]]
               :scopes (into {[] node [edge] node [other] node} (map child [first-use second-use]))}
        prune #(-> (#'analysis/remove-replaced-sources % ctx impl) :scopes)
        result (prune graph)]
    (is (= {:type {} :fields []} (get-in result [[edge] :configured-contract])))
    (let [json-paths (fn [row]
                       (reduce #(update %1 %2 (partial mapv str)) row [:scope-path :target-path :projection-path]))
          stored {::analysis/read-declaration (fn [_] {:bindings (mapv json-paths rows)})}]
      (is (= result (:scopes (#'analysis/remove-replaced-sources graph stored impl)))))
    (is (= node (result []) (result [other])))
    (is (= node ((prune (update graph :scopes dissoc [edge first-use])) [edge])))
    (is (= graph (#'analysis/remove-replaced-sources graph ctx (assoc-in impl [owner :argument-paths :arg] [source]))))
    (doseq [kind [:projections :input-routes]]
      (is (= node ((prune (assoc graph kind [{:source (update address 1 conj target)}])) [edge]))))))


(deftest grouped-demands-preserve-wrappers-defaults-and-sibling-independence
  (let [[parent first-id second-id sibling] (repeatedly 4 random-uuid)
        field {:id parent :required false
               :type [:secret {:a :text :b :int}]
               :fields [{:id first-id :name :a :type :text :default nil :required false}
                        {:id second-id :name :b :type :int :required false}]}
        contract {:type {:group (:type field) :other :int}
                  :fields [field {:id sibling :type :int :required false}]}
        demand (fn [& paths]
                 (#'projections/demanded-contract {} contract (for [path paths] [nil path])))
        expected (-> contract
                     (assoc-in [:fields 0 :required] true)
                     (assoc-in [:fields 0 :fields 1 :required] true))]
    (is (= contract (demand [parent first-id])))
    (is (= expected (demand [parent first-id] [parent second-id] [parent])))
    (is (= expected (demand [parent] [parent second-id] [parent first-id])))))


(deftest dependency-order-is-stable-for-shared-leaves-and-detects-cycles
  (let [root [(random-uuid) []]
        [a b c d] (sort-by context/address-sort-key (repeatedly 4 #(vector root [(random-uuid)])))
        edges (array-map c [d] b [d] a [c b])]
    (is (= [d b c a] (projections/value-order edges)))
    (is (= [d b c a] (projections/value-order (assoc edges a [b c]))))
    (is (thrown? clojure.lang.ExceptionInfo (projections/value-order (assoc edges d [a]))))))
