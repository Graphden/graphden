(ns graphden.input.lookup-abi-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.input.lookup-abi :as lookup]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.input.surface :as surface]
    [graphden.input.variables :as variables]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(deftest text-key-enumeration-retains-the-map-and-key-checks
  (let [scope [(random-uuid) []]
        keys-id (ids/fn-id "core.collections" :keys)
        field (ids/slot-id keys-id :map)
        address [scope [field]]
        value-type (variables/type-in-scope scope 'v)
        expected [:map :text value-type]
        entry {:namespace "core.collections" :name :keys :collection-op :map-keys :fn-id keys-id :args '{:map [:map k v]} :return '[:list k] :effects #{}}
        node {:signature-source {:base-fn-id keys-id :root-entry entry :argument-paths {:map [field]}}
              :signature {:return [:list :text]}
              :bindings {address {:reference {:mode :value :actual-type :any}}}}
        proof (fn [node expected] (lookup/keys-map-read-domain {:scopes {[] node}} address expected :invoke))
        domain (proof node expected)
        check (validator/build domain)
        value {"text" nil "other" {:child false}}]
    (is (= [:map :text :any] domain))
    (is (= value (check value)))
    (doseq [invalid [nil [] {:keyword 42}]]
      (is (thrown? clojure.lang.ExceptionInfo (check invalid))))
    (is (nil? (proof node [:map :text 'different])))
    (doseq [changed [(assoc-in node [:signature-source :root-entry :return] '[:list v])
                     (assoc-in node [:signature :return] [:list value-type])
                     (assoc-in node [:configured-contract :fields] [{:id (random-uuid) :type value-type}])
                     (assoc-in node [:bindings address :reference :mode] :projection)
                     (assoc-in node [:signature-source :base-fn-id] (random-uuid))]]
      (is (nil? (proof changed expected))))))


(deftest assert-eq-keeps-the-checked-text-list-validator-at-its-actual-read
  (let [id (ids/fn-id "sample" :compare)
        field (ids/slot-id id :actual)
        address [[(random-uuid) []] [field]]
        domain [:list :text]
        source {:base-fn-id id :root-entry {:fn-id id :name :compare :namespace "sample" :control-op :assert-equal
                                            :args '{:actual a :expected a} :return 'a :effects #{}}
                :argument-paths {:actual [field] :expected [(ids/slot-id id :expected)]}}
        node {:signature-source source :bindings {address {:reference {:mode :value :actual-type domain}}}}
        proof (fn [n] (#'ir/field-read-type {:scopes {[] n}} {} address domain :invoke))
        check (validator/build (proof node))]
    (is (= ["get"] (check ["get"])))
    (is (thrown? clojure.lang.ExceptionInfo (check [:get])))
    (is (nil? (proof (assoc-in node [:bindings address :reference :actual-type] [:list :int]))))
    (is (nil? (proof (assoc-in node [:signature-source :base-fn-id] (random-uuid)))))))


(defn- native-source
  [module n fields result]
  (let [id (ids/fn-id module n)]
    {:base-fn-id id :root-entry {:fn-id id :name n :collection-op ({:contains? :has-key :empty? :is-empty :count :size :pairs->map :collect-pairs :update-vals :transform-values} n) :map-key-arg (when (= n :assoc) :key) :lookup-mode ({:get :key :get-in :path} n) :namespace module :args fields :return result :effects #{}}
     :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys fields))}))


(deftest empty-check-keeps-the-private-key-binder-local
  (let [source (native-source "core.collections" :empty? '{:coll [:union :null :text [:map a :any] [:list :any]]} :bool)
        id (:base-fn-id source)
        scope [(random-uuid) []]
        address [scope (get-in source [:argument-paths :coll])]
        binder (variables/type-in-scope (variables/implementation-scope id scope) 'a)
        expected [:union :null :text [:list :any] [:map binder :any]]
        node {:signature-source source :signature {:return :bool}}
        graph {:scopes {[] node} :substitution {}}
        check #(lookup/native-dictionary-check-domain % address expected)]
    (is (= [:union :null :text [:list :any] [:map :any :any]] (check graph)))
    (is (nil? (check (assoc graph :substitution {binder :text}))))
    (is (nil? (check (assoc-in graph [:scopes [] :signature-source :root-entry :return] :any))))
    (is (nil? (check (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:db}))))))


(deftest native-key-selection-uses-only-its-private-map-key-binder
  (let [source (assoc-in (native-source "core.collections" :select-keys
                                        '{:m [:union :null [:map a :any]] :ks [:list :keyword]} [:map :keyword :any]) [:root-entry :collection-op] :select-fields)
        id (:base-fn-id source)
        scope [(random-uuid) []]
        address [scope (get-in source [:argument-paths :m])]
        implementation (variables/implementation-scope id scope)
        binder (variables/type-in-scope implementation 'a)
        expected [:union :null [:map binder :any]]
        node {:signature-source source :signature {:return [:map :keyword :any]}}
        graph {:scopes {[] node} :substitution {}}]
    (is (= [:union :null [:map :any :any]] (lookup/native-dictionary-check-domain graph address expected)))
    (is (nil? (lookup/native-dictionary-check-domain
                (assoc-in graph [:scopes [] :signature :return] [:map binder :any]) address expected)))
    (is (nil? (lookup/native-dictionary-check-domain
                (assoc graph :substitution {binder :keyword}) address expected)))
    (is (nil? (lookup/native-dictionary-check-domain
                (assoc-in graph [:scopes [] :signature-source :root-entry :effects] #{:db}) address expected)))))


(deftest optional-list-input-keeps-the-empty-native-map-enumeration
  (let [[root binding field] (repeatedly 3 random-uuid)
        scope [root [binding]]
        address [[root []] [field]]
        result [:list [:list :any]]
        expected [:union :null result]
        enumerator (assoc-in (native-source "core.collections" :vals '{:map [:map k v]} '[:list v]) [:root-entry :collection-op] :map-values)
        reversed (native-source "core.collections" :reverse '{:coll [:list a]} '[:list a])
        check (fn [source type]
                (let [id (:base-fn-id source)
                      bound {:binding-id binding :expected-type type
                             :expression {:kind :ref :fn-id id}
                             :reference {:mode :value :actual-type result}}
                      analysis {:scopes {[] {:bindings {address bound}}
                                         [binding] {:fn-id id :signature-source source :signature {:return result}}}}
                      expressions {address {:op :invoke :scope scope :binding-id binding :target-id id :type type}}]
                  (some-> (#'ir/shallow-invocation-read analysis expressions {scope source} address type)
                          mapped/build-check)))
        optional (check enumerator expected)]
    (is (nil? (optional nil)))
    (is (= [[1]] (optional [[1]])))
    (is (thrown? clojure.lang.ExceptionInfo (optional [1])))
    (is (thrown? clojure.lang.ExceptionInfo ((check reversed expected) nil)))
    (is (nil? (check enumerator result)))))


(deftest nested-lookups-keep-the-nil-default-of-a-forwarded-keyword-dictionary
  (let [[owner outer-id inner-id field alias-field] (repeatedly 5 random-uuid)
        root [owner []]
        outer [owner [outer-id]]
        inner [owner [outer-id inner-id]]
        source [root [field]]
        input-alias [inner [alias-field]]
        dict [:union :null [:map :keyword :any]]
        reader (native-source "core.collections" :get
                              '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any} :any)
        address (fn [scope name] [scope (get-in reader [:argument-paths name])])
        literal (fn [t value] {:reference {:mode :literal :actual-type t} :expression {:kind :value :value value}})
        reference (fn [at id target]
                    {:address at :binding-id id :reference {:mode :value :actual-type :any}
                     :expression {:kind :ref :fn-id target}})
        projection (fn [[scope path :as source] t]
                     {:binding-id (random-uuid)
                      :reference {:mode :projection :source source :actual-type t}
                      :expression {:kind :projection :scope scope :path path}})
        inner-coll (update (projection input-alias :any) :reference assoc :nil-when-absent? true)
        getter (fn [scope id coll key]
                 {:fn-id id :signature-source reader :signature {:return :any}
                  :bindings {(address scope :coll) coll
                             (address scope :key) (literal :keyword key)
                             (address scope :default) (literal :null nil)}})
        outer-ref (reference [root [(random-uuid)]] outer-id outer-id)
        graph {:scopes {[] {:configured-contract {:fields [{:id field :type dict}]}
                            :bindings {source {:expected-type dict :reference {:mode :value :actual-type dict}}}}
                        [outer-id] (getter outer outer-id (reference (address outer :coll) inner-id inner-id) :reason)
                        [outer-id inner-id] (assoc-in (getter inner inner-id inner-coll :error-data)
                                                      [:bindings input-alias] (projection source dict))}}
        reads? #(lookup/keyword-map-field? % outer-ref)]
    (is (reads? graph))
    (is (not (reads? (assoc-in graph [:scopes [] :bindings source :reference :actual-type] :any))))
    (is (not (reads? (assoc-in graph [:scopes [outer-id inner-id] :bindings input-alias :reference :source] input-alias))))
    (is (not (reads? (assoc-in graph [:scopes [outer-id inner-id] :bindings (address inner :default)]
                               (literal :bool false)))))))


(deftest native-lookup-checks-the-materialized-dictionary-domain
  (let [scope [(random-uuid) []]
        binding-id (random-uuid)
        producer [(first scope) [binding-id]]
        dictionary [:map :text :any]
        expected [:union :null [:list :any] dictionary [:set :any]]
        reader (native-source "core.collections" :get
                              '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any)
        native (update (native-source "app.layout" :_layout-safe-strip-facts {:elements :any :graph :any} dictionary)
                       :root-entry assoc :materialized-result? true)
        target (:base-fn-id native)
        address [scope (get-in reader [:argument-paths :coll])]
        binding {:binding-id binding-id :expected-type expected :expression {:kind :ref :fn-id target}
                 :reference {:mode :value :actual-type dictionary}}
        analysis {:scopes {[] {:signature-source reader :bindings {address binding}}
                           [binding-id] {:fn-id target :signature-source native :signature {:return dictionary}}}}
        expressions {address {:op :invoke :type expected :scope producer :binding-id binding-id :target-id target}}
        scopes {scope reader producer native}
        prove #(lookup/materialized-dictionary-input %1 %2 %3 address expected)
        check (validator/build (prove analysis expressions scopes))
        value {"node" {:details nil}}]
    (is (= dictionary (prove analysis expressions scopes)))
    (is (identical? value (check value)))
    (is (thrown? clojure.lang.ExceptionInfo (check {:node nil})))
    (is (nil? (prove analysis expressions (update-in scopes [producer :root-entry] dissoc :materialized-result?))))
    (is (nil? (prove (assoc-in analysis [:scopes [binding-id] :signature :return] :any) expressions scopes)))
    (is (nil? (prove analysis (assoc-in expressions [address :binding-id] (random-uuid)) scopes)))))


(deftest keys-treats-a-missing-optional-map-as-empty
  (let [[owner getter-id binding-id] (repeatedly 3 random-uuid)
        scope [owner []]
        child [owner [binding-id]]
        keys-abi (assoc-in (native-source "core.collections" :keys '{:map [:map k v]} '[:list k]) [:root-entry :collection-op] :map-keys)
        get-abi (native-source "core.collections" :get '{:coll [:union :null [:list :any] [:map a :any]]
                                                         :key :any :default :any} :any)
        path (get-in keys-abi [:argument-paths :map])
        address [scope path]
        expected (variables/type-in-scope scope '[:map k v])
        port (fn [name] [child (get-in get-abi [:argument-paths name])])
        literal (fn [type value] {:reference {:mode :literal :actual-type type} :expression {:kind :value :value value}})
        getter {:fn-id getter-id :signature-source get-abi :signature {:return :any}
                :bindings {(port :coll) {:binding-id (random-uuid)}
                           (port :key) (literal :keyword :result)
                           (port :default) (literal :null nil)}}
        node {:declared-contract {:fields [{:id (first path) :type '[:map k v]}]}
              :signature-source keys-abi
              :bindings {address {:address address :binding-id binding-id :expected-type expected
                                  :reference {:mode :value :actual-type :any}
                                  :expression {:kind :ref :fn-id getter-id}}}}
        graph {:scopes {[] node [binding-id] getter}}
        domain #(lookup/keys-map-read-domain % address expected :invoke)
        check (validator/build (domain graph))]
    (is (nil? (check nil)))
    (is (= {:name nil} (check {:name nil})))
    (is (thrown? clojure.lang.ExceptionInfo (check [])))
    (is (nil? (domain (assoc-in graph [:scopes [binding-id] :bindings (port :default)] (literal :bool false)))))
    (is (nil? (domain (assoc-in graph [:scopes [] :declared-contract :fields 0 :type] [:map :any :any]))))))


(def ^:private empty-source
  (native-source "core.collections" :empty? '{:coll [:union :null :text [:list :any] [:map a :any]]} :bool))


(deftest empty-reads-a-supplied-text-list-at-its-declared-physical-alias
  (let [owner (random-uuid) binding-id (random-uuid) type-id (random-uuid) scope [owner []]
        [field] (get-in empty-source [:argument-paths :coll]) alias-id (ids/slot-id owner :items)
        address [scope [field]] source [scope [alias-id]] expected [:union :null [:list :text]]
        declared {:type-id type-id :type expected}
        graph {:scopes {[] {:fn-id owner :signature-source empty-source
                            :configured-contract {:fields [(assoc declared :id field :name :coll) (assoc declared :id alias-id :name :items)]}
                            :bindings {address {:binding-id binding-id :expected-type expected
                                                :expression {:kind :projection :scope scope :path [alias-id]}
                                                :reference {:mode :projection :source source :actual-type expected}}}}}
               :public-input {:routes {[:items] {:address source :origin-field-id alias-id :name :items :kind :input-field
                                                 :whole-bindable? true :required-now? true :type expected :completion-type expected}}}}
        expressions {address {:op :read :source source :type expected} source {:op :supplied :type expected}}
        scopes {scope empty-source}
        proof #(lookup/empty-operand-read-type %1 %2 scopes address expected)
        checked (validator/build (proof graph expressions))]
    (is (= expected (proof graph expressions)))
    (is (= [true true false] (mapv (comp empty? checked) [nil [] ["id"]])))
    (is (thrown? clojure.lang.ExceptionInfo (checked [7])))
    (is (nil? (proof graph (assoc-in expressions [source :op] :literal))))
    (is (nil? (proof (assoc-in graph [:public-input :routes [:items] :origin-field-id] (random-uuid)) expressions)))
    (is (nil? (proof (assoc-in graph [:scopes [] :configured-contract :fields 0 :type-id] (random-uuid)) expressions)))
    (is (nil? (proof (assoc-in graph [:scopes [] :signature-source :root-entry :return] :text) expressions)))))


(deftest empty-validates-the-return-of-the-checked-text-or-map-producer
  (doseq [[native actual inputs]
          [[(native-source "core.strings" :str-trim {:string :text} :text) :text ["" "tag"]]
           [(native-source "core.collections" :pairs->map {:entries [:list :any]} [:map :any :any]) [:map :any :any] [{} {:key nil}]]]]
    (let [owner (random-uuid) scope [owner []] id (random-uuid) child [owner [id]] target (random-uuid)
          path (get-in empty-source [:argument-paths :coll]) address [scope path] variable (variables/type-in-scope scope 'a)
          expected (variables/type-in-scope scope (get-in empty-source [:root-entry :args :coll]))
          graph {:scopes {[] {:signature {:return :bool} :signature-source empty-source
                              :bindings {address {:binding-id id :expected-type expected :expression {:kind :ref :fn-id target}
                                                  :reference {:mode :value :actual-type actual}}}}
                          [id] {:fn-id target :signature {:return actual} :signature-source native}}}
          scopes {scope empty-source child (assoc native :target-id target)}
          exprs {address {:op :invoke :scope child :target-id target :type expected}}
          proof #(lookup/empty-operand-read-type %1 %2 %3 address expected)
          check (validator/build (proof graph exprs scopes))]
      (is (= actual (proof graph exprs scopes)))
      (is (= [true false] (mapv (comp empty? check) inputs)))
      (is (nil? (proof (assoc-in graph [:scopes [] :signature :return] variable) exprs scopes)))
      (is (nil? (proof graph (assoc-in exprs [address :target-id] (random-uuid)) scopes)))
      (is (nil? (proof graph exprs (assoc-in scopes [child :root-entry :effects] #{:db-read})))))))


(deftest projected-dictionary-keeps-the-typed-reader-and-the-original-default
  (let [owner (random-uuid) scope [owner []] source [scope [(random-uuid)]]
        getter [owner [(random-uuid)]] producer [owner (conj (second getter) (random-uuid))]
        field [(random-uuid)] address [scope field]
        native (ids/fn-id "core.collections" :get) producer-id (random-uuid) type [:map :uuid :text]
        paths (into {} (map (fn [name] [name [(ids/slot-id native name)]])) [:coll :key :default])
        abi {:base-fn-id native :argument-paths paths
             :root-entry {:fn-id native :name :get :lookup-mode :key :namespace "core.collections" :effects #{} :return :any
                          :args '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any}}}
        facts {:base-fn-id producer-id :root-entry {:fn-id producer-id :return {:paths type}} :argument-paths {}}
        arguments {[getter (:key paths)] {:op :literal :value :paths} [getter (:default paths)] {:op :literal :value {}}
                   [getter (:coll paths)] {:op :invoke :scope producer :target-id producer-id}}
        expressions (assoc arguments address {:op :read :source source} source {:op :invoke :scope getter :target-id native})
        scopes {getter abi producer facts}
        projection (fn [[owner path :as source]]
                     {:reference {:mode :projection :source source} :expected-type type
                      :expression {:kind :projection :scope owner :path path}})
        analysis {:scopes {[] {:bindings {address (projection source)}}
                           (second getter) {:fn-id native :signature-source abi}
                           (second producer) {:fn-id producer-id :signature-source facts :signature {:return {:paths type}}}}}
        prove #(lookup/projected-dictionary-result analysis % scopes address type)]
    (is (= type (prove expressions)))
    (doseq [drift [(assoc-in expressions [[getter (:default paths)] :value] {:foreign 1})
                   (assoc-in expressions [[getter (:key paths)] :value] :foreign)
                   (assoc-in expressions [[getter (:coll paths)] :target-id] (random-uuid))
                   (assoc-in expressions [address :source] [scope [(random-uuid)]])]]
      (is (nil? (prove drift))))
    (is (nil? (lookup/projected-dictionary-result (assoc-in analysis [:scopes (second producer) :signature :return] {:paths :text})
                                                  expressions scopes address type)))
    (let [input-alias [scope [(random-uuid)]]
          through-alias (-> analysis
                            (assoc-in [:scopes [] :bindings address] (projection input-alias))
                            (assoc-in [:scopes [] :bindings input-alias] (projection source)))
          cells (-> expressions (assoc-in [address :source] input-alias) (assoc input-alias {:op :read :source source}))
          check #(lookup/projected-dictionary-result through-alias % scopes address type)]
      (is (= type (check cells)))
      (is (nil? (check (assoc-in cells [input-alias :nil-when-absent?] true)))))))


(deftest projected-dictionary-can-use-the-checked-lookup-result-of-a-jsonb-field
  (let [owner (random-uuid)
        scope [owner []]
        getter (random-uuid)
        producer (random-uuid)
        address [scope [(random-uuid)]]
        type [:map :uuid [:union :null :text]]
        record {:via-names type}
        get-abi (native-source "core.collections" :get
                               '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any} :any)
        facts (native-source "web.crud" :_free-arg-facts {} record)
        literal (fn [value type]
                  {:expression {:kind :value :value value} :reference {:mode :literal :actual-type type}})
        reference (fn [binding target type]
                    {:binding-id binding :expression {:kind :ref :fn-id target}
                     :reference {:mode :value :actual-type type}})
        operand (fn [name] [[owner [getter]] (get-in get-abi [:argument-paths name])])
        graph {:scopes {[] {:bindings {address (assoc (reference getter (:base-fn-id get-abi) type) :address address)}}
                        [getter] {:fn-id (:base-fn-id get-abi) :signature-source get-abi
                                  :signature {:return type}
                                  :bindings {(operand :coll) (reference producer (:base-fn-id facts) record)
                                             (operand :key) (literal :via-names :keyword)
                                             (operand :default) (literal {} :empty-map)}}
                        [getter producer] {:fn-id (:base-fn-id facts) :signature-source facts
                                           :signature {:return record}}}}
        projected {:expected-type type :expression {:kind :projection :scope scope :path (second address)}
                   :reference {:mode :projection :source address :actual-type :jsonb}}]
    (is (= type (lookup/dictionary-projection-type graph projected)))
    (is (nil? (lookup/dictionary-projection-type graph (assoc-in projected [:reference :mode] :capture))))
    (is (nil? (lookup/dictionary-projection-type
                (assoc-in graph [:scopes [getter] :bindings (operand :default)] (literal nil :null)) projected)))
    (is (nil? (lookup/dictionary-projection-type
                (assoc-in graph [:scopes [getter producer] :signature-source :base-fn-id] (random-uuid)) projected)))))


(deftest nullable-first-retains-a-producer-list-and-its-item-check
  (let [owner (random-uuid) edge (random-uuid) scope [owner []] child [owner [edge]]
        item 'element expected [:union :null [:list item]]
        first-abi (native-source "core.collections" :first '{:coll [:union :null [:list a]]} '[:union :null a])
        filter-abi (native-source "core.hof" :filter '{:pred [:fn {:item a} :bool #{} :unknown] :coll [:union :null [:list a]]} '[:list a])
        address [scope (get-in first-abi [:argument-paths :coll])]
        filtered [child (get-in filter-abi [:argument-paths :coll])]
        source [child [(random-uuid)]] reader [child [(random-uuid)]]
        callback [child (get-in filter-abi [:argument-paths :pred])]
        expressions {address {:op :invoke :scope child} filtered {:op :read :source source}
                     source {:op :supplied} reader {:op :supplied :type :text :declared-collection-type item}}
        scopes {scope first-abi child filter-abi}
        analysis {:scopes {[] {:signature-source first-abi :bindings {address {:expected-type expected}}}
                           [edge] {:signature-source filter-abi :signature {:return [:list item]}
                                   :bindings {filtered {:expected-type [:list item]}}}}}
        closures {callback {:parameters [:item] :type [:fn {:item item} :bool #{}]
                            :call-sites [{:address reader :name :item}]}}
        check #(lookup/lookup-item-list-type %1 %2 scopes closures address %3)
        domain (check analysis expressions expected)
        validate (validator/build domain)]
    (is (= [:list :text] domain))
    (is (= ["a"] (vec (validate ["a"]))))
    (is (thrown? clojure.lang.ExceptionInfo (doall (validate [false]))))
    (is (nil? (check (assoc-in analysis [:scopes [edge] :signature :return] [:list :any]) expressions expected)))
    (is (nil? (check (assoc-in analysis [:scopes [] :signature-source :base-fn-id] (random-uuid)) expressions expected)))
    (is (nil? (check analysis expressions [:union :null :bool [:list item]])))
    (is (nil? (check analysis (assoc-in expressions [address :op] :supplied) expected)))))


(deftest a-nullable-list-arm-keeps-the-original-keyword-map-list-check
  (let [address [[(random-uuid) []] [(random-uuid)]]
        list-type [:list [:map :keyword :any]]
        expected [:union :null list-type]
        graph {:scopes {[] {:bindings {address {:reference {:mode :value :actual-type list-type}}}}}}
        domain (#'ir/field-read-type graph {} address expected :invoke)
        check (validator/build domain)]
    (is (= list-type domain))
    (let [opaque (Object.) value [{:name false :opaque opaque}]]
      (is (identical? value (check value))))
    (is (thrown? clojure.lang.ExceptionInfo (check [{"bad-key" false}])))
    (is (thrown? clojure.lang.ExceptionInfo (check [false])))
    (is (nil? (#'ir/field-read-type (assoc-in graph [:scopes [] :bindings address :reference :actual-type] [:list :any]) {} address expected :invoke)))))


(deftest a-concrete-parameter-keeps-the-checked-runtime-domain-of-each-native-reader
  (let [scope [(random-uuid) []]
        abi (native-source "core.collections" :first '{:coll [:union :null [:list a]]} '[:union :null a])
        analysis {:scopes {[] {:signature-source abi}}}
        scopes {scope abi}
        first-read {:address [scope (get-in abi [:argument-paths :coll])]
                    :type (variables/type-in-scope scope '[:union :null [:list a]])}
        site {:address [scope [(random-uuid)]] :type [:list :text]}
        check #(boolean (#'ir/checked-native-parameter? analysis %1 [:list :text] %2))]
    (is (check scopes [site first-read]))
    (is (not (check scopes [first-read])))
    (is (not (check {} [site first-read])))
    (is (not (check scopes [site (assoc first-read :type [:union :null [:list :int]])])))
    (is (not (check scopes [site (assoc first-read :type [:union :null [:list 'another]])])))))


(deftest any-parameter-needs-an-independent-native-reader
  (let [scope [(random-uuid) []]
        abi (native-source "core.strings" :name '{:value a} [:union :null :text])
        binder (variables/type-in-scope scope 'a)
        site {:address [scope [(random-uuid)]] :type :any}
        reader {:address [scope (get-in abi [:argument-paths :value])] :type binder}
        check (fn [native subst field]
                (#'ir/checked-native-parameter? {:scopes {[] {:signature-source native}} :substitution subst}
                                                {scope native} :any [site field]))]
    (is (check abi {} reader))
    (is (not (check abi {binder :text} reader)))
    (is (not (check abi {} (assoc reader :type :text))))
    (is (not (check abi {} (assoc reader :type 'unrelated))))
    (is (not (check (assoc-in abi [:root-entry :return] 'a) {} reader)))
    (is (not (check (assoc-in abi [:root-entry :args :second] 'a) {} reader)))))


(deftest first-checks-its-closed-list-arm-after-an-eager-list-operation
  (let [owner (random-uuid) edge (random-uuid) target (random-uuid) scope [owner []] child [owner [edge]]
        list-type [:list :text] expected [:union :null list-type]
        read-abi (native-source "core.collections" :first '{:coll [:union :null [:list a]]} '[:union :null a])
        make-abi (native-source "core.collections" :reverse '{:coll [:list a]} '[:list a])
        address [scope (get-in read-abi [:argument-paths :coll])]
        expr {address {:op :invoke :scope child :target-id target :binding-id edge :type expected}}
        bound {:expected-type expected :expression {:kind :ref :fn-id target} :binding-id edge
               :reference {:mode :value :actual-type list-type}}
        graph {:scopes {[] {:signature-source read-abi :bindings {address bound}}
                        [edge] {:fn-id target :signature-source make-abi :signature {:return list-type}}}}
        scopes {scope read-abi child make-abi}
        proof #(lookup/lookup-item-list-type %1 %2 %3 {} address expected)
        checked (validator/build (proof graph expr scopes))]
    (is (= expected (proof graph expr scopes)))
    (is (= [nil ["a"]] (mapv checked [nil ["a"]])))
    (is (thrown? clojure.lang.ExceptionInfo (checked [7])))
    (is (nil? (proof graph (assoc-in expr [address :binding-id] (random-uuid)) scopes)))
    (is (nil? (proof graph expr (assoc-in scopes [child :root-entry :effects] #{:db-read}))))
    (is (nil? (proof (assoc-in graph [:scopes [edge] :signature :return] [:list :int]) expr scopes)))))


(deftest materialized-vector-record-can-add-an-exact-refined-integer
  (let [root (random-uuid) owner [root []] at [owner [(random-uuid)]]
        paths (fn [[owner path]] [owner (conj path (random-uuid))])
        outer (paths owner) inner (paths outer) vector-scope (paths inner) limit-scope (paths outer)
        assoc-abi (native-source "core.collections" :assoc '{:map [:union :null [:map a :any]] :key :any :value :any} :any)
        ports (:argument-paths assoc-abi)
        assoc-abi (assoc-in assoc-abi [:root-entry :physical-abi :arguments]
                            (into {} (map (fn [[k [id]]] [k {:field-id id}])) ports))
        vector-abi (assoc-in (native-source "core.collections" :vec '{:coll [:list a]} '[:list a]) [:root-entry :collection-op] :realize-vector)
        scopes {outer assoc-abi inner assoc-abi vector-scope vector-abi}
        operand (fn [scope k] [scope (ports k)])
        base {:from :fn-execution :select [:*] :order-by [[:started-at :desc]]}
        where [:list [:union :keyword [:list :any]]]
        partial-result {:from :keyword :select [:list :keyword] :order-by [:list [:list :keyword]] :where where}
        limit [:refine :int [:>= 0]]
        expected (assoc partial-result :limit limit)
        calls [[at outer :jsonb expected]
               [(operand outer :map) inner [:union :null [:map :keyword :any]] partial-result]
               [(operand outer :value) limit-scope limit :any]
               [(operand inner :value) vector-scope :any where]]
        literals [[(operand outer :key) :limit] [(operand inner :key) :where] [(operand inner :map) base]]
        add-call (fn [m [[scope :as address] [_ path :as child] type result]]
                   (let [id (random-uuid) edge (peek path)]
                     (-> m
                         (assoc-in [:scopes path :fn-id] id)
                         (assoc-in [:scopes path :signature :return] result)
                         (assoc-in [:scopes path :signature-source] (scopes child))
                         (assoc-in [:scopes (second scope) :bindings address]
                                   {:binding-id edge :expected-type type :expression {:kind :ref :fn-id id}
                                    :reference {:mode :value :actual-type result}})
                         (assoc-in [:expressions address] {:op :invoke :type type :scope child :target-id id :binding-id edge}))))
        initial (reduce (fn [m [[scope :as address] value]]
                          (-> m
                              (assoc-in [:scopes (second scope) :bindings address]
                                        {:binding-id (random-uuid) :expression {:kind :value :value value}
                                         :reference {:mode :literal :actual-type (if (keyword? value) :keyword :jsonb)}})
                              (assoc-in [:expressions address] {:op :literal :value value})))
                        (reduce add-call {} calls) literals)
        graph (-> initial
                  (assoc-in [:scopes (second outer) :configured-contract :fields] [{:id (first (ports :value)) :type limit}])
                  (assoc-in [:scopes (second outer) :obligations]
                            [{:address (operand outer :value) :kind :value-type :trigger :field-read :expected-type limit}]))
        proof #(lookup/materialized-assoc-read-type % (:expressions %) scopes at expected)
        sample (assoc base :limit 20 :where [:= [:id 1]])]
    (is (= expected (proof graph)))
    (is (= sample (validator/validate! expected sample)))
    (doseq [bad [(assoc sample :limit -1) (assoc sample :order-by [["bad"]]) (assoc sample :where [false])]]
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! expected bad))))
    (doseq [[path stale] [[[:expressions (operand outer :key) :value] :different]
                          [[:expressions (operand outer :map) :binding-id] (random-uuid)]
                          [[:expressions (operand inner :value) :op] :supplied]
                          [[:expressions (operand inner :map) :value :order-by] [["started-at" "desc"]]]
                          [[:scopes (second vector-scope) :signature-source :base-fn-id] (random-uuid)]
                          [[:scopes (second outer) :obligations] []]
                          [[:scopes (second outer) :configured-contract :fields 0 :type] :any]
                          [[:scopes (second limit-scope) :signature :return] :int]
                          [[:scopes (second inner) :signature :return] (dissoc partial-result :order-by)]
                          [[:scopes (second outer) :bindings (operand outer :key) :reference :mode] :value]]]
      (is (nil? (proof (assoc-in graph path stale)))))))


(deftest secret-input-retains-its-marker-across-a-dynamic-lookup
  (let [writer (assoc-in (native-source "sample" :store
                                        {:path :text :credential [:secret :text] :target-kind :keyword
                                         :target-id [:union :null :uuid]} :int)
                         [:root-entry :effects] #{:db :network})
        reader (native-source "core.collections" :get
                              '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any)
        [owner via target] (repeatedly 3 random-uuid)
        root [owner []]
        child [owner [via]]
        address [root (get-in writer [:argument-paths :credential])]
        key-address [child (get-in reader [:argument-paths :key])]
        fallback [child (get-in reader [:argument-paths :default])]
        marked [:secret :text]
        bound {:expected-type marked :reference {:mode :value :actual-type :any}
               :expression {:kind :ref :fn-id target} :binding-id via}
        model {:scopes {[] {:signature-source writer :bindings {address bound}}
                        [via] {:fn-id target :signature-source reader}}}
        scopes {root writer child reader}
        expressions {address {:op :invoke :type marked :scope child :target-id target :binding-id via}
                     key-address {:op :literal :value :password}
                     fallback {:op :literal :value nil}}
        check #(lookup/secret-text-read model %1 %2 address %3)]
    (is (= marked (check expressions scopes marked)))
    (is (nil? (check expressions scopes :text)))
    (is (nil? (check expressions (assoc-in scopes [root :root-entry :effects] #{}) marked)))
    (is (nil? (check expressions (assoc-in scopes [child :root-entry :name] :other) marked)))
    (doseq [changed [(assoc-in expressions [address :target-id] (random-uuid))
                     (assoc-in expressions [address :type] :text)
                     (assoc-in expressions [key-address :op] :read)
                     (assoc-in expressions [fallback :value] "other")
                     (dissoc expressions fallback)]]
      (is (nil? (check changed scopes marked))))))


(deftest wider-record-requires-a-checked-path-to-an-extra-key
  (let [[owner edge builder field tail] (repeatedly 5 random-uuid)
        scope [owner []]
        child [owner [edge]]
        id (ids/fn-id "core.collections" :get-in)
        signature {:namespace "core.collections" :name :get-in :lookup-mode :path :fn-id id :effects #{} :return :any
                   :args '{:map [:union :null [:map a :any]] :path [:list [:union :int :keyword :text]] :default :any}}
        paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys (:args signature)))
        native {:root-entry signature :base-fn-id id :argument-paths paths}
        path [scope (:path paths)]
        operand [scope (:map paths)]
        scopes {scope native child {:generated-list {:append-only? true :operands [:item-0]}
                                    :argument-paths {:item-0 [field] :tail [tail]}}}
        graph {:scopes {[] {:signature-source native
                            :bindings {path {:expression {:kind :ref :fn-id builder} :binding-id edge
                                             :reference {:mode :value}}}}
                        [edge] {:fn-id builder}}}
        expressions {operand {:op :read :type {:uri :text}}
                     path {:op :invoke :target-id builder :binding-id edge :scope child}
                     [child [field]] {:op :literal :value :path-params}
                     [child [tail]] {:op :literal :value []}}
        lookup #(lookup/extra-record-key graph % scopes scope)]
    (is (= operand (lookup expressions)))
    (is (nil? (lookup (assoc-in expressions [[child [field]] :value] :uri))))
    (is (nil? (lookup (assoc-in expressions [[child [field]] :op] :supplied))))
    (is (nil? (lookup (assoc-in expressions [[child [tail]] :value] [:id]))))
    (is (nil? (lookup (assoc-in expressions [path :target-id] (random-uuid)))))
    (is (nil? (lookup (assoc-in expressions [operand :op] :literal))))))


(deftest keys-retains-text-only-from-a-proven-fresh-map
  (let [[root get-id outer-id inner-id a b c] (repeatedly 7 random-uuid)
        native #(ids/fn-id "core.collections" %)
        address [[root []] [(ids/slot-id (native :keys) :map)]]
        coll [[root [a]] [(ids/slot-id (native :get) :coll)]]
        value [[root [a b]] [(ids/slot-id (native :assoc) :value)]]
        edge (fn [id fn-id] {:binding-id id :reference {:mode :value} :expression {:kind :ref :fn-id fn-id}})
        literal (fn [x] {:value-present true :value x})
        fresh (fn [id k]
                {:fn-id id :signature-source (native-source "core.collections" :assoc '{:map [:union :null [:map a :any]] :key :any :value :any} :any)
                 :signature {:resolved-bindings {:map (literal {}) :key (literal k) :value {:address value}}}})
        graph {:scopes {[] {:signature-source (assoc-in (native-source "core.collections" :keys '{:map [:map k v]} '[:list k]) [:root-entry :collection-op] :map-keys)
                            :bindings {address (edge a get-id)}}
                        [a] {:fn-id get-id :signature-source {:base-fn-id (native :get) :root-entry {:lookup-mode :key}}
                             :signature {:resolved-bindings {:coll {:address coll} :key (literal "post")}}
                             :bindings {coll (edge b outer-id)}}
                        [a b] (assoc (fresh outer-id "post") :bindings {value (edge c inner-id)})
                        [a b c] (fresh inner-id "handler")}}
        proven? #(lookup/literal-text-keys? % address)]
    (is (proven? graph))
    (is (proven? (assoc-in graph [:scopes [a]] (fresh get-id "handler"))))
    (is (not (proven? (assoc-in graph [:scopes [a] :signature :resolved-bindings :key] (literal "missing")))))
    (is (not (proven? (assoc-in graph [:scopes [a b c]] (fresh inner-id :handler)))))
    (is (not (proven? (assoc-in graph [:scopes [a b c] :signature :resolved-bindings :map] (literal {:extra 1})))))
    (is (not (proven? (assoc-in graph [:scopes [a b] :bindings value :reference :mode] :graph-callable))))
    (is (not (proven? (assoc-in graph [:scopes [a b c] :fn-id] (random-uuid)))))))


(deftest generic-get-domains-preserve-the-set-alternative-only-for-the-native-shape
  (doseq [expected '[[:union :null [:list :any] [:map a :any]]
                     [:union :null [:list :any] [:map k :any] [:set :any]]]]
    (is (lookup/jsonb-get-collection-type? expected)))
  (doseq [unexpected '[[:union :null [:list :any] [:map a :any] [:set :text]]
                       [:union :null [:list :any] [:map :text :any] [:set :any]]
                       [:union :null [:map a :any] [:set :any]]
                       [:union :null [:list :any] [:map a :any] [:set :any] :text]]]
    (is (not (lookup/jsonb-get-collection-type? unexpected)))))


(deftest optional-dictionary-alias-checks-the-value-at-the-consuming-lookup
  (let [[owner source field edge] (repeatedly 4 random-uuid)
        path [edge]
        scope [owner path]
        id (ids/fn-id "core.collections" :get)
        coll [(ids/slot-id id :coll)]
        expected [:map :keyword :any]
        nullable [:union :null expected]
        address [scope [field]]
        local-entry {:address address :expected-type expected
                     :expression {:kind :projection :scope [owner []] :path [source]}
                     :reference {:mode :projection :source [[owner []] [source]] :actual-type nullable}}
        entry {:fn-id id :name :get :lookup-mode :key :namespace "core.collections" :effects #{} :return :any
               :args '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any}}
        reader {:reference {:mode :projection :source address :actual-type expected}
                :expression {:kind :projection :scope scope :path [field]}}
        parent {:id source :type nullable :required false :default nil}
        graph {:fn-id owner
               :scopes {[] {:configured-contract {:fields [parent]}}
                        path {:signature-source {:base-fn-id id :root-entry entry :argument-paths {:coll coll}}
                              :configured-contract {:fields [{:id field :type expected :required false}]}
                              :bindings {address local-entry [scope coll] reader}}}}
        proof #(lookup/optional-dictionary-read % local-entry)]
    (is (= expected (proof graph)))
    (doseq [changed [(update-in graph [:scopes [] :configured-contract :fields 0] dissoc :default)
                     (assoc-in graph [:scopes path :signature-source :root-entry :effects] #{:db})
                     (assoc-in graph [:scopes path :bindings [scope coll] :reference :source] [[owner []] [source]])
                     (assoc-in graph [:scopes path :configured-contract :fields 0 :required] true)]]
      (is (nil? (proof changed))))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! (proof graph) nil)))))


(deftest a-fixed-zipmap-distinguishes-explicit-nil-from-truncated-keys
  (let [[owner k v c key-list value-list] (repeatedly 6 random-uuid)
        zip (ids/fn-id "core.collections" :zipmap)
        constant (ids/fn-id "core.logic" :const)
        native (fn [id module label args result]
                 {:base-fn-id id
                  :root-entry {:fn-id id :namespace module :name label :args args :return result :effects #{}}
                  :argument-paths (into {} (for [key (keys args)] [key [(ids/slot-id id key)]]))})
        call (fn [edge target]
               {:binding-id edge :expression {:kind :ref :fn-id target} :reference {:mode :value}})
        root [owner []]
        kp [root [(ids/slot-id zip :keys)]]
        vp [root [(ids/slot-id zip :vals)]]
        item [[owner [v]] [(random-uuid)]]
        edge (fn [from path id] {:from from :to [owner path] :mode :value :target-fn-id id})
        literal (fn [x] {:value-present true :value x})
        plan {:dependencies [(edge kp [k] key-list) (edge vp [v] value-list) (edge item [v c] constant)]
              :scopes {[] {:signature-source (assoc-in (native zip "core.collections" :zipmap '{:keys [:list k] :vals [:list v]} '[:map k v]) [:root-entry :collection-op] :pair-lists)
                           :bindings {kp (call k key-list) vp (call v value-list)}}
                       [k] {:fn-id key-list :signature-source {:generated-list {:append-only? true :operands [:a :b]}}
                            :signature {:resolved-bindings {:a (literal :first) :b (literal :last) :tail (literal [])}}}
                       [v] {:fn-id value-list :signature-source {:generated-list {:append-only? true :operands [:a]}
                                                                 :argument-paths {:a (second item)}}
                            :bindings {item (call c constant)}
                            :signature {:resolved-bindings {:tail (literal [])}}}
                       [v c] {:fn-id constant :signature-source (assoc-in (native constant "core.logic" :const '{:value a} 'a) [:root-entry :constructor-kind] :reference)
                              :signature {:resolved-bindings {:value (literal nil)}}}}}
        check #(#'lookup/null-zipmap-entry? %1 root %2 %3)]
    (is (check plan :first (literal true)))
    (is (check plan :last (literal nil)))
    (is (not (check plan :last (literal false))))
    (is (not (check plan :last {})))
    (is (not (check (assoc-in plan [:scopes [v c] :signature :resolved-bindings :value] (literal "x")) :first nil)))
    (is (not (check (assoc-in plan [:scopes [k] :signature :resolved-bindings :b] (literal :first)) :first nil)))
    (is (not (check (assoc-in plan [:scopes [v] :signature :resolved-bindings :tail] (literal [false])) :last (literal nil))))
    (is (not (check (update plan :dependencies pop) :first nil)))))


(deftest json-membership-retains-the-native-collection-check
  (let [source (native-source "core.collections" :contains?
                              '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any} :bool)
        scope [(random-uuid) []]
        address [scope (get-in source [:argument-paths :coll])]
        field [(random-uuid)]
        binding {:reference {:mode :projection :actual-type :jsonb :source [scope field]}
                 :expression {:kind :projection :scope scope :path field} :expected-type :jsonb}
        node {:signature-source source :signature {:return :bool} :bindings {address binding}}
        check #(lookup/jsonb-reader-domain {:scopes {[] %} :substitution {}} address)]
    (is (= [:union :null [:list :any] [:map :any :any] [:set :any]] (check node)))
    (doseq [changed [(assoc-in node [:bindings address :reference :actual-type] :any)
                     (assoc-in node [:bindings address :expression :path] [(random-uuid)])
                     (assoc-in node [:signature-source :root-entry :effects] #{:db})
                     (assoc-in node [:signature-source :root-entry :return] :any)]]
      (is (nil? (check changed))))))


(deftest a-fixed-zipmap-preserves-the-list-at-a-known-key
  (let [[owner z v] (repeatedly 3 random-uuid)
        native (fn [label args result]
                 (let [id (ids/fn-id "core.collections" label)]
                   {:base-fn-id id
                    :root-entry {:fn-id id :namespace "core.collections" :name label :args args :return result :effects #{}}
                    :argument-paths (into {} (for [key (keys args)] [key [(ids/slot-id id key)]]))}))
        reader (assoc-in (native :get '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any} :any)
                         [:root-entry :lookup-mode] :key)
        zip (assoc-in (native :zipmap '{:keys [:list k] :vals [:list v]} '[:map k v]) [:root-entry :collection-op] :pair-lists)
        coll [[owner []] (get-in reader [:argument-paths :coll])]
        vals-address [[owner [z]] (get-in zip [:argument-paths :vals])]
        call (fn [id] {:binding-id id :expression {:kind :ref :fn-id id} :reference {:mode :value}})
        keys-path [:scopes [z] :signature :resolved-bindings :keys :value]
        graph {:dependencies [{:from coll :to [owner [z]] :target-fn-id z :mode :value}
                              {:from vals-address :to [owner [z v]] :target-fn-id v :mode :value}]
               :scopes {[] {:bindings {coll (call z)}}
                        [z] {:fn-id z :signature-source zip :bindings {vals-address (call v)}
                             :signature {:resolved-bindings {:keys {:value-present true :value [:count :items]}}}}
                        [z v] {:fn-id v :signature-source {:generated-list {:append-only? true :operands [:a :b]}}
                               :signature {:resolved-bindings {:tail {:value-present true :value []}
                                                               :a {:type :int} :b {:type [:list :text]}}}}}}
        read-list #(lookup/fixed-list-result %1 [owner []] reader {:value-present true :value %2} [:union :int [:list :text]])]
    (is (= [:list :text] (read-list graph :items)))
    (is (nil? (read-list graph :count)))
    (is (nil? (read-list graph :missing)))
    (is (nil? (read-list (assoc-in graph keys-path [:items :items]) :items)))
    (is (nil? (read-list (assoc-in graph keys-path [:count :items :extra]) :items)))
    (is (nil? (read-list (update graph :dependencies pop) :items)))))


(deftest lookup-mode-belongs-to-the-implementation
  (let [id (random-uuid)
        signature {:fn-id id :namespace "example" :name :read-entry :lookup-mode :key
                   :args '{:coll [:union :null [:list :any] [:map a :any]] :key :any :default :any}
                   :effects #{} :return :any}
        operand #(lookup/collection-argument % 'a)]
    (is (= {:argument :coll :path [(ids/slot-id id :coll)]} (operand signature)))
    (is (nil? (operand (assoc signature :lookup-mode :path))))
    (is (nil? (operand (assoc signature :effects #{:io}))))
    (is (nil? (operand (assoc (dissoc signature :lookup-mode)
                              :namespace "core.collections" :name :get :fn-id (ids/fn-id "core.collections" :get)))))))


(deftest positional-selection-needs-a-verified-closed-prefix
  (let [source (assoc-in (native-source "core.collections" :first '{:coll [:union :null [:list a]]} '[:union :null a])
                         [:root-entry :collection-op] :first-item)
        root (random-uuid)
        scope [root []]
        address [scope (get-in source [:argument-paths :coll])]
        edge (random-uuid)
        child (random-uuid)
        ref {:binding-id edge :expression {:kind :ref :fn-id child} :reference {:mode :value}}
        items {:fn-id child
               :signature-source {:generated-list {:append-only? true :operands [:item-0 :item-1]}}
               :signature {:resolved-bindings {:item-0 {:type :text :value-present true :value "a"}
                                               :item-1 {:type :int :value-present true :value 1}
                                               :tail {:value-present true :value []}}}}
        graph {:scopes {[] {:bindings {address ref}} [edge] items}
               :dependencies [{:from address :to [root [edge]] :mode :value :target-fn-id child}]}
        result #(lookup/positional-result % scope source [:union :null :int :text])]
    (is (= :text (result graph)))
    (is (nil? (result (dissoc graph :dependencies))))
    (is (nil? (result (update-in graph [:scopes [edge] :signature :resolved-bindings] dissoc :tail))))
    (is (nil? (result (assoc-in graph [:scopes [edge] :signature :resolved-bindings :item-0 :value-present] false))))
    (is (nil? (lookup/positional-result graph scope source [:union :int :null])))
    (is (nil? (lookup/positional-result graph scope (assoc-in source [:root-entry :effects] #{:db})
                                        [:union :text :null])))))


(deftest lookup-evidence-follows-the-current-edge-at-the-indexed-offset
  (let [address [[(random-uuid) []] [(random-uuid)]]
        child [(ffirst address) [(random-uuid)]]
        id (random-uuid)
        edge {:from address :to child :mode :value :target-fn-id id}
        graph {:dependencies [{} edge] ::surface/dependency-indices {address 1}}
        valid? #(#'lookup/value-edge? % address child id)]
    (is (valid? graph))
    (is (valid? (dissoc graph ::surface/dependency-indices)))
    (doseq [patch [{:mode :identity} {:from nil} {:to nil} {:target-fn-id (random-uuid)}]]
      (is (not (valid? (update-in graph [:dependencies 1] merge patch)))))
    (is (not (valid? (assoc-in graph [::surface/dependency-indices address] 0))))))
