(ns graphden.input.obligations-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.context :as context]
    [graphden.input.obligations :as obligations]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]))


(deftest coincident-field-read-checks-retain-the-configured-type-in-either-order
  (let [owner (random-uuid)
        field (random-uuid)
        address [[owner []] [field]]
        scheme '[:fn {:arg b} c]
        graph {:scopes {[] {:configured-contract {:fields [{:id field :type scheme}]}}}}
        configured {:code :runtime-type-obligation :address address}
        inherited #(assoc configured :expected-type %)
        separate #(obligations/separate (assoc graph :diagnostics %))]
    (doseq [diagnostics [[configured (inherited :any)] [(inherited :any) configured]
                         [configured configured (inherited scheme)] [(inherited :any) (inherited :any)]]
            :let [result (separate diagnostics)
                  expected (if (every? #(= :any (:expected-type %)) diagnostics) :any scheme)]]
      (is (= :checked (:status result)))
      (is (= [[address expected :field-read]] (mapv (juxt :address :expected-type :trigger) (:obligations result))))
      (is (= (:obligations result) (get-in result [:scopes [] :obligations]))))
    (doseq [diagnostics [[configured (inherited :text)] [(inherited :text) configured]]]
      (is (= {:type :input/unresolved-contract :code :conflicting-runtime-obligations
              :address address :kind :value-type :trigger :field-read}
             (try (separate diagnostics)
                  nil
                  (catch clojure.lang.ExceptionInfo error (ex-data error))))))))


(deftest unary-read-contracts-preserve-the-position-and-types
  (let [field (random-uuid)
        address [[(random-uuid) []] [field]]
        declared [:fn {:request :jsonb} :bool #{} :unknown]
        positional [:fn {:arg :jsonb} :bool #{} :unknown]
        check #(hash-map :code :runtime-type-obligation :address address :expected-type %)
        separate (fn [types]
                   (obligations/separate {:scopes {[] {:configured-contract {:fields [{:id field :type declared}]}}}
                                          :diagnostics (mapv check types)}))]
    (doseq [[expected :as types] [[declared positional] [positional declared]]]
      (is (= [expected] (mapv :expected-type (:obligations (separate types))))))
    (doseq [other [(assoc positional 1 {:arg :text}) (assoc positional 2 :text)
                   (assoc positional 3 #{:db}) '[:fn {:arg a} :bool #{} :unknown]]]
      (is (= :conflicting-runtime-obligations
             (try (separate [declared other])
                  nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest a-projected-native-call-keeps-its-declared-result-check
  (let [owner (random-uuid)
        native (ids/fn-id "fixture.control" :apply-direct)
        fields (into {} (map (fn [name] [name [(ids/slot-id native name)]])) [:func :arg])
        address [[owner []] (:func fields)]
        declared [:fn {:hsql :jsonb} [:list :jsonb] :any :unknown]
        broader '[:fn {:arg :jsonb} [:union :null :text [:list :any] [:map a :any]] :any :unknown]
        node {:configured-contract {:fields [{:id (first (:func fields)) :type declared}]}
              :signature-source {:base-fn-id native :argument-paths fields
                                 :root-entry {:fn-id native :namespace "fixture.control" :name :apply-direct :control-op :apply-one
                                              :args '{:func [:fn {:arg a} b :any :unknown] :arg a}
                                              :return 'b :effects #{}}}
              :bindings {address {:expected-type declared
                                  :reference {:mode :projection :actual-type declared}}}}
        separate (fn [node types]
                   (obligations/separate
                     {:scopes {[] node}
                      :diagnostics (mapv #(hash-map :code :runtime-type-obligation :address address :expected-type %) types)}))]
    (doseq [types [[declared broader] [broader declared]]]
      (is (= [declared] (mapv :expected-type (:obligations (separate node types))))))
    (doseq [[scope candidate] [[node (assoc broader 1 {:arg :text})]
                               [node (assoc broader 2 [:list :text])]
                               [(assoc-in node [:signature-source :base-fn-id] owner) broader]
                               [(update-in node [:signature-source :root-entry] dissoc :control-op) broader]
                               [(assoc-in node [:signature-source :root-entry :control-op] :invoke-one) broader]
                               [(assoc-in node [:signature-source :argument-paths :arg] [(random-uuid)]) broader]
                               [(assoc-in node [:bindings address :reference :actual-type] broader) broader]]]
      (is (= :conflicting-runtime-obligations
             (try (separate scope [declared candidate])
                  nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest a-concrete-dictionary-implies-a-broader-read-check-in-either-order
  (let [owner (random-uuid)
        field (random-uuid)
        address [[owner []] [field]]
        dictionary [:map :uuid [:list [:map :keyword :any]]]
        open-values [:map :uuid :any]
        union [:union :null [:list :any] open-values]
        graph {:scopes {[] {:configured-contract {:fields [{:id field :type dictionary}]}}}}
        separate (fn [checks]
                   (obligations/separate
                     (assoc graph :diagnostics
                            (mapv #(hash-map :code :runtime-type-obligation :address address :expected-type %) checks))))]
    (doseq [narrow [dictionary open-values]
            broad (if (= narrow dictionary) [open-values union] [union])
            checks [[narrow broad] [broad narrow]]]
      (let [result (separate checks)]
        (is (= [[address narrow :field-read]]
               (mapv (juxt :address :expected-type :trigger) (:obligations result))))))
    (doseq [checks [[[:map :keyword :any] union]
                    [dictionary [:map :uuid :text]]
                    [{:id :uuid} union]]]
      (is (= :conflicting-runtime-obligations
             (try (separate checks) nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest a-checked-list-retains-its-element-validation
  (let [owner (random-uuid)
        field (random-uuid)
        address [[owner []] [field]]
        narrow [:list [:list :any]]
        graph {:scopes {[] {:configured-contract {:fields [{:id field :type narrow}]}}}}
        separate (fn [types]
                   (obligations/separate
                     (assoc graph :diagnostics
                            (mapv #(hash-map :code :runtime-type-obligation :address address :expected-type %) types))))]
    (doseq [[expected :as types] [[:sequence [:list :any]] [[:list :any] :sequence]]]
      (is (= [[expected :field-read]]
             (mapv (juxt :expected-type :trigger) (:obligations (separate types))))))
    (let [lookup-domain '[:union :null [:list :any] [:map a :any] [:set :any]]]
      (doseq [types [[:sequence lookup-domain] [lookup-domain :sequence]]]
        (is (= [:sequence] (mapv :expected-type (:obligations (separate types)))))))
    (doseq [broad [:sequence [:list :any] [:union :null [:list :any]]]
            types [[narrow broad] [broad narrow]]]
      (is (= [narrow] (mapv :expected-type (:obligations (separate types))))))
    (doseq [other [[:list :text] [:list :keyword] '[:list a]]]
      (is (= :conflicting-runtime-obligations
             (try (separate [narrow other]) nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest a-nullable-record-read-retains-the-keyword-dictionary-check
  (let [field (random-uuid)
        address [[(random-uuid) []] [field]]
        record [:union :null {:method :keyword}]
        dictionary [:union :null [:map :keyword :any]]
        check #(hash-map :code :runtime-type-obligation :address address :expected-type %)]
    (doseq [[first-type second-type] [[record dictionary] [dictionary record]]]
      (let [result (obligations/separate
                     {:scopes {[] {:configured-contract {:fields [{:id field :type :any}]}}}
                      :diagnostics (mapv check [first-type second-type])})]
        (is (= [[address first-type [second-type] :field-read]]
               (mapv (juxt :address :expected-type :additional-types :trigger) (:obligations result))))))))


(deftest a-json-collection-reader-retains-both-checks
  (let [field (random-uuid)
        address [[(random-uuid) []] [field]]
        collection [:union :null [:list :any] [:map :any :any]]
        separate (fn [checks]
                   (obligations/separate
                     {:scopes {[] {:configured-contract {:fields [{:id field :type :any}]}}}
                      :diagnostics (mapv #(hash-map :code :runtime-type-obligation
                                                    :address address :expected-type %) checks)}))]
    (doseq [checks [[collection :jsonb] [:jsonb collection] [:jsonb collection :jsonb]]]
      (is (= [[collection [:jsonb]]]
             (mapv (juxt :expected-type :additional-types) (:obligations (separate checks))))))
    (is (= :conflicting-runtime-obligations
           (try (separate [:jsonb [:union :null :keyword [:list :any]]]) nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))


(deftest a-concrete-arm-covers-the-read-independently-of-other-union-arms
  (let [owner (random-uuid)
        field (random-uuid)
        address [[owner []] [field]]
        envelope '[:union :null [:list :any] [:map k :any]]
        separate (fn [narrow broad]
                   (-> {:scopes {[] {:configured-contract {:fields [{:id field :type narrow}]}}}
                        :diagnostics (mapv #(hash-map :code :runtime-type-obligation :address address :expected-type %) [broad narrow])}
                       obligations/separate :obligations first :expected-type))]
    (let [headers [:union :null [:map :text :text]]
          lookup [:union :null [:list :any] [:map :text :any]]]
      (is (= headers (separate headers lookup)))
      (is (= headers (separate lookup headers)))
      (is (= :conflicting-runtime-obligations
             (try (separate [:union :null :bool] lookup) nil
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))
    (let [keyword-dictionary [:union :null [:map :keyword :any]]
          dictionary [:union :null [:map :any :any]]]
      (is (= keyword-dictionary (separate keyword-dictionary dictionary)))
      (is (= keyword-dictionary (separate dictionary keyword-dictionary)))
      (doseq [unrelated [[:union :null [:map :text :any]] [:union :null [:map :any :text]] envelope]]
        (is (= :conflicting-runtime-obligations (try (separate keyword-dictionary unrelated) nil
                                                     (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))
    (is (= [:list :text] (separate [:list :text] envelope)))
    (is (= {:id :uuid} (separate {:id :uuid} [:union :null [:map :any :any]])))
    (is (= :conflicting-runtime-obligations (try (separate {:id :uuid} envelope) nil
                                                 (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest equal-shapes-from-independent-binders-remain-distinct-checks
  (let [owner (random-uuid)
        field (random-uuid)
        address [[owner []] [field]]
        rich '[:union :null [:map a :any]]
        left (variables/type-in-scope [owner [(random-uuid)]] rich)
        right (variables/type-in-scope [owner [(random-uuid)]] rich)
        graph {:scopes {[] {:configured-contract {:fields [{:id field :type left}]}}}
               :diagnostics (mapv #(hash-map :code :runtime-type-obligation :address address :expected-type %) [left right])}]
    (is (not= left right))
    (is (= :conflicting-runtime-obligations
           (try (obligations/separate graph)
                nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))


(deftest a-native-collection-read-retains-its-narrow-record-check
  (let [get-id (ids/fn-id "core.collections" :get)
        field (ids/slot-id get-id :coll)
        scope [(random-uuid) []]
        implementation (variables/implementation-scope get-id scope)
        dictionary-key (variables/type-in-scope implementation 'a)
        collection '[:union :null [:list :any] [:map a :any] [:set :any]]
        record {:reason :text}
        check {:code :container-type-obligation :address [scope [field]]}
        checks (mapv #(assoc check :expected-type %) [record (variables/type-in-scope implementation collection)])
        node {:configured-contract {:fields [{:id field :type record :fields []}]}
              :signature {:return :any}
              :signature-source {:base-fn-id get-id :argument-paths {:coll [field]}
                                 :root-entry {:fn-id get-id :namespace "core.collections" :name :get :lookup-mode :key :effects #{}
                                              :args {:coll collection :key :any :default :any} :return :any}}}
        graph {:scopes {[] node} :diagnostics checks :substitution {}}]
    (doseq [checks [checks (reverse checks)]]
      (is (= [[record :container-materialization]]
             (mapv (juxt :expected-type :trigger) (:obligations (obligations/separate (assoc graph :diagnostics checks)))))))
    (is (= :conflicting-runtime-obligations
           (try (obligations/separate (assoc graph :substitution {dictionary-key :text}))
                nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))


(deftest checks-use-the-frozen-body-of-their-named-type
  (let [field (random-uuid)
        address [[(random-uuid) []] [field]]
        rich [:union :keyword :null]
        configured {:scopes {[] {:configured-contract {:fields [{:id field :type :tag}]}}}}
        diag {:code :runtime-type-obligation :address address}
        check (fn [diagnostics] (:obligations (obligations/separate (assoc configured :diagnostics diagnostics))))]
    (context/call-with-types {:aliases {:tag rich}}
                             (fn []
                               (doseq [diagnostics [[diag (assoc diag :expected-type rich)]
                                                    [(assoc diag :expected-type rich) diag]]]
                                 (is (= [rich] (mapv :expected-type (check diagnostics)))))
                               (is (thrown? clojure.lang.ExceptionInfo (check [diag (assoc diag :expected-type :text)])))))))


(deftest materializing-a-refined-record-retains-the-keyword-dictionary-check
  (let [field (random-uuid)
        address [[(random-uuid) []] [field]]
        status [:refine :int [:and [:>= 100] [:<= 599]]]
        record {:status status :headers [:union :null [:map :any :any]] :body :any}
        dictionary [:union :null [:map :keyword :any]]
        separate (fn [checks]
                   (:obligations
                     (obligations/separate
                       {:scopes {[] {:configured-contract {:fields [{:id field :type record :fields []}]}}}
                        :diagnostics (mapv #(hash-map :code :container-type-obligation
                                                      :address address :expected-type %) checks)})))]
    (doseq [checks [[record dictionary] [dictionary record] [dictionary record dictionary]]]
      (is (= [[record [dictionary] :container-materialization]]
             (mapv (juxt :expected-type :additional-types :trigger) (separate checks)))))
    (let [narrow (assoc record :headers [:map :any :any])]
      (doseq [checks [[record narrow] [narrow record]]]
        (is (= [narrow] (mapv :expected-type (separate checks))))))
    (doseq [checks [[record [:map :text :any]]
                    [record (dissoc record :body)]
                    [record (assoc record :headers [:map :keyword :any])]
                    [record [:map :keyword :text]]
                    [(assoc record :status [:refine :int [:unsupported]]) dictionary]
                    [(assoc record :status [:fn {:arg :text} :int]) dictionary]]]
      (is (= :conflicting-runtime-obligations
             (try (separate checks) nil
                  (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest projected-jsonb-count-retains-both-checks-only-for-an-independent-key
  (let [id (ids/fn-id "core.collections" :count)
        coll (ids/slot-id id :coll)
        scope [(random-uuid) []]
        address [scope [coll]]
        source [scope [(random-uuid)]]
        a (variables/type-in-scope (variables/implementation-scope id scope) 'a)
        domain [:union :null :text [:list :any] [:map a :any]]
        closed [:union :null :text [:list :any] [:map :any :any]]
        node {:configured-contract {:fields [{:id coll :type :jsonb}]}
              :bindings {address {:reference {:mode :projection :actual-type :jsonb :source source}
                                  :expression {:kind :projection :scope scope :path (second source)}
                                  :expected-type :jsonb}}
              :signature-source {:base-fn-id id :argument-paths {:coll [coll]}
                                 :root-entry {:fn-id id :namespace "core.collections" :name :count :collection-op :size
                                              :effects #{} :return :non-negative-int
                                              :args '{:coll [:union :null :text [:list :any] [:map a :any]]}}}}
        checks (fn [n types]
                 (:obligations
                   (obligations/separate
                     {:scopes {[] n} :substitution {}
                      :diagnostics (mapv #(hash-map :code :runtime-type-obligation :address address :expected-type %) types)})))]
    (doseq [types [[:jsonb domain] [domain :jsonb]]]
      (is (= [[closed [:jsonb]]] (mapv (juxt :expected-type :additional-types) (checks node types))))
      (doseq [bad [(assoc-in node [:signature :return] a)
                   (assoc-in node [:bindings address :reference :actual-type] :any)
                   (assoc-in node [:signature-source :root-entry :effects] #{:db})
                   (assoc-in node [:bindings address :expression :path] [(random-uuid)])]]
        (is (= :conflicting-runtime-obligations
               (try (checks bad types) nil
                    (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))))
