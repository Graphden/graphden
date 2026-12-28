(ns graphden.input.list-read-domain-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(defn- hof-source
  [name fields]
  (let [id (ids/fn-id "core.hof" name)]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace "core.hof" :name name :args fields :return '[:list a] :effects #{}}
     :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]]) (keys fields)))}))


(deftest projected-filter-result-validates-rows-at-sort
  (let [sort-source (assoc-in (hof-source :sort-by '{:coll [:union :null [:list a]] :key-fn [:fn {:item a} b #{} :unknown]}) [:root-entry :collection-op] :order-items)
        filter-source (assoc-in (hof-source :filter '{:coll [:union :null [:list a]] :pred [:fn {:item a} :bool #{} :unknown]}) [:root-entry :collection-op] :filter-items)
        root (random-uuid)
        scope [root [(random-uuid)]]
        address [scope (get-in sort-source [:argument-paths :coll])]
        source [scope [(random-uuid)]]
        writer (random-uuid)
        child [root (conj (second scope) writer)]
        target (random-uuid)
        rows-type [:list [:list :any]]
        expected [:union :null rows-type]
        expressions {address {:op :read :type expected :source source}
                     source {:op :invoke :type :sequence :scope child :target-id target :binding-id writer}}
        bindings {address {:binding-id (random-uuid) :expected-type expected
                           :expression {:kind :projection :scope scope :path (second source)}
                           :reference {:mode :projection :source source :actual-type [:list :any]}}
                  source {:binding-id writer :expected-type :sequence :expression {:kind :ref :fn-id target}
                          :reference {:mode :value :actual-type rows-type}}}
        analysis {:scopes {(second scope) {:signature-source sort-source :bindings bindings}
                           (second child) {:fn-id target :signature-source filter-source :signature {:return rows-type}}}}
        scopes {scope sort-source child filter-source}
        prove #(domain/projected-filter-sort-read-type analysis %1 %2 address expected)
        checked (prove expressions scopes)]
    (is (= expected checked))
    (when checked
      (let [inner (lazy-seq (throw (ex-info "Unexpected inner realization" {})))
            rows [inner]
            validate (validator/build checked)]
        (is (identical? rows (validate rows)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (validate ["scalar"])))))
    (is (nil? (domain/projected-filter-sort-read-type
                (assoc-in analysis [:scopes (second child) :signature :return] [:list :any])
                expressions scopes address expected)))
    (is (= expected (domain/projected-filter-sort-read-type
                      (-> analysis
                          (assoc-in [:scopes (second child) :signature :return] [:list :any])
                          (assoc-in [:scopes (second scope) :bindings source :reference :actual-type] [:list :any]))
                      expressions scopes address expected)))
    (is (nil? (prove (assoc-in expressions [address :presence-source] source) scopes)))
    (is (nil? (prove (assoc-in expressions [source :binding-id] (random-uuid)) scopes)))
    (is (nil? (prove expressions (assoc-in scopes [scope :argument-paths :coll] [(random-uuid)]))))
    (is (nil? (prove expressions (assoc-in scopes [child :root-entry :effects] #{:io}))))))


(deftest narrowed-filter-input-checks-both-branches-and-dictionary-keys
  (let [source (assoc-in (hof-source :filter '{:coll [:union :null [:list a]] :pred [:fn {:item a} :bool #{} :unknown]}) [:root-entry :collection-op] :filter-items)
        id (ids/fn-id "core.logic" :if)
        choice {:base-fn-id id
                :root-entry {:fn-id id :namespace "core.logic" :name :if :control-op :choose
                             :args '{:test :any :then a :else b} :return '[:union a b] :effects #{}}
                :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) [:test :then :else])}
        [root first-id second-id] (repeatedly 3 random-uuid)
        outer [root []]
        branch [root [first-id]]
        child [root [first-id second-id]]
        address [outer (get-in source [:argument-paths :coll])]
        blank [branch (get-in choice [:argument-paths :then])]
        other [branch (get-in choice [:argument-paths :else])]
        rows [:list [:union :null [:map :any :any]]]
        expected [:union :null [:list [:union :null [:map :keyword :any]]]]
        edge (fn [writer target type]
               {:binding-id writer :expected-type type :expression {:kind :ref :fn-id target}
                :reference {:mode :value :actual-type rows}})
        analysis {:scopes {[] {:signature-source source :bindings {address (edge first-id id expected)}}
                           [first-id] {:fn-id id :signature-source choice :signature {:return rows}
                                       :bindings {blank {:expression {:kind :value :value []}}
                                                  other (edge second-id (:base-fn-id source) rows)}}
                           [first-id second-id] {:fn-id (:base-fn-id source) :signature-source source :signature {:return rows}}}}
        expressions {address {:op :invoke :scope branch :target-id id :binding-id first-id :type expected}
                     blank {:op :literal :value []}
                     other {:op :invoke :scope child :target-id (:base-fn-id source) :binding-id second-id :type rows}}
        scopes {outer source branch choice child source}
        proof #(domain/nullable-realized-list-type analysis %1 %2 address expected)
        type (proof expressions scopes)]
    (is (= expected type))
    (when type
      (let [check (validator/build type)]
        (is (= [nil {:id 1}] (check [nil {:id 1}])))
        (is (thrown? clojure.lang.ExceptionInfo (check [{"id" 1}])))))
    (is (nil? (proof (assoc-in expressions [blank :value] [nil]) scopes)))
    (is (nil? (proof (assoc-in expressions [other :binding-id] first-id) scopes)))
    (is (nil? (proof expressions (assoc-in scopes [child :root-entry :effects] #{:db}))))
    (is (nil? (proof expressions (dissoc scopes outer))))))


(defn- consumer
  [module name fields result]
  (let [id (ids/fn-id module name)]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace module :name name :args fields :return result :effects #{}}
     :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]]) (keys fields)))}))


(deftest filter-rows-must-be-consumed-by-the-checked-vector
  (let [filter-source (assoc-in (hof-source :filter '{:coll [:union :null [:list a]] :pred [:fn {:item a} :bool #{} :unknown]}) [:root-entry :collection-op] :filter-items)
        vec-source (assoc-in (consumer "core.collections" :vec '{:coll [:list a]} '[:list a]) [:root-entry :collection-op] :realize-vector)
        [root writer target] (repeatedly 3 random-uuid)
        scope [root []]
        child [root [writer]]
        address [scope (get-in vec-source [:argument-paths :coll])]
        scopes {scope vec-source child filter-source}
        check (fn [scopes row]
                (let [t [:list row]
                      invocation {:op :invoke :type t :scope child :target-id target :binding-id writer}
                      bound {:binding-id writer :expected-type t :expression {:kind :ref :fn-id target}
                             :reference {:mode :value :actual-type t}}
                      analysis {:scopes {[] {:signature-source vec-source :bindings {address bound}}
                                         [writer] {:fn-id target :signature-source filter-source :signature {:return t}}}}]
                  (domain/filtered-records-for-vec analysis {address invocation} scopes address t)))
        row {:message :any :summary :text}]
    (is (= [:list row] (check scopes row)))
    (let [optional {:finished-at [:union :null :text]}]
      (is (= [:list optional] (check scopes optional))))
    (is (nil? (check scopes {:messages [:union :null [:list :text]]})))
    (is (nil? (check scopes {:messages [:list :text]})))
    (is (nil? (check (assoc-in scopes [child :root-entry :effects] #{:db}) row)))
    (is (nil? (check (assoc-in scopes [scope :argument-paths :coll] [(random-uuid)]) row)))))


(deftest comparison-requires-the-actual-filter-item
  (let [filter-source (assoc-in (hof-source :filter '{:coll [:union :null [:list a]] :pred [:fn {:item a} :bool #{} :unknown]}) [:root-entry :collection-op] :filter-items)
        equal (assoc-in (consumer "core.logic" :equal? '{:a a :b a} :bool) [:root-entry :control-op] :compare-equal)
        root (random-uuid)
        owner [root []]
        scope [root [(random-uuid)]]
        address [scope (get-in equal [:argument-paths :a])]
        item [scope [(random-uuid)]]
        pred [owner (get-in filter-source [:argument-paths :pred])]
        row {:rule [:union :null :text] :fn-ids [:list :text]}
        scopes {owner filter-source scope equal}
        expressions {address {:op :read :type row :source item :nil-when-absent? true} item {:op :supplied :type row}}
        bound {:expected-type row :reference {:source item :mode :projection :actual-type row}}
        analysis {:scopes {[] {:signature-source filter-source}
                           (second scope) {:signature-source equal :bindings {address bound}}}}
        closure {:parameters [:item] :call-sites [{:name :item :address item}] :type [:fn {:item row} :bool #{} :unknown]}
        prove #(domain/filter-item-comparison analysis expressions scopes {%1 %2} address row)]
    (is (= row (prove pred closure)))
    (is (nil? (prove pred (assoc-in closure [:call-sites 0 :address] address))))
    (is (nil? (prove pred (assoc-in closure [:type 1 :item] :any))))
    (is (nil? (prove [owner (get-in filter-source [:argument-paths :coll])] closure)))))


(deftest collection-behavior-requires-the-actual-registered-implementation
  (let [id (ids/fn-id "fixture.rows" :columns)
        source {:base-fn-id id :argument-paths {:map [(ids/slot-id id :map)]}
                :root-entry {:fn-id id :namespace "fixture.rows" :name :columns
                             :args '{:map [:map k v]} :return '[:list k] :effects #{}
                             :collection-op :map-keys}}
        root [(random-uuid) []]
        graph {:scopes {[] {:signature-source source}}}]
    (is (domain/collection-op? graph {root source} root :map-keys))
    (doseq [changed [(update source :root-entry dissoc :collection-op)
                     (assoc-in source [:root-entry :effects] #{:db})
                     (assoc-in source [:root-entry :name] :other)
                     (assoc-in source [:argument-paths :map] [(random-uuid)])
                     (assoc-in source [:root-entry :return] '[:list v])]]
      (is (not (domain/collection-op? changed :map-keys)))
      (is (not (domain/collection-op? graph {root changed} root :map-keys))))))
