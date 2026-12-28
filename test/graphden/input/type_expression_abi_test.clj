(ns graphden.input.type-expression-abi-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.type-expression-abi :as type-expression]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(deftest native-type-decoder-preserves-its-wire-values-at-a-proved-reader
  (let [root (random-uuid)
        edge (random-uuid)
        scope [root []]
        child [root [edge]]
        abi (fn [module name args returned]
              (let [id (ids/fn-id module name)]
                {:base-fn-id id
                 :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
                 :root-entry {:fn-id id :namespace module :name name :lookup-mode (when (= name :get) :key) :args args :return returned :effects #{}}}))
        declared [:union :keyword :text [:list :any] [:map :keyword :any]]
        reader (abi "core.logic" :nil? '{:value a} :bool)
        decoder (assoc-in (abi "sample" :decode {:payload :jsonb} declared) [:root-entry :decodes-type?] true)
        target (:base-fn-id decoder)
        address [scope (get-in reader [:argument-paths :value])]
        scopes {scope reader child decoder}
        analysis {:scopes {[] {:signature-source reader
                               :bindings {address {:binding-id edge :expression {:kind :ref :fn-id target}
                                                   :reference {:mode :value :actual-type declared}}}}
                           [edge] {:fn-id target :signature-source decoder}}}
        expressions {address {:op :invoke :type declared :binding-id edge :target-id target :scope child}}
        build #(type-expression/build-check (type-expression/read-check %1 %2 %3 address %4))]
    (binding [types/*type-aliases-override* (atom {:type-expression declared})]
      (let [check (build analysis expressions scopes declared)]
        (doseq [value [nil 'a :text 42 false [:list 'a] {:expected :text}]]
          (is (= value (check value))))
        (doseq [invalid [#{} {"expected" :text} (Object.)]]
          (is (thrown? clojure.lang.ExceptionInfo (check invalid)))))
      (is (nil? (build analysis expressions scopes :keyword)))
      (is (nil? (build analysis expressions (assoc-in scopes [child :root-entry :effects] #{:db}) declared)))
      (is (nil? (build analysis (assoc-in expressions [address :op] :supplied) scopes declared)))
      (is (nil? (build (assoc-in analysis [:scopes [] :metadata-proofs edge :type-override-fn-id] (random-uuid))
                       expressions scopes declared)))
      (let [nullable (types/make-union [:null declared])
            candidate-reader (abi "sample" :matches-type? {:operand nullable :expected declared} :bool)
            candidate [scope (get-in candidate-reader [:argument-paths :operand])]
            analysis (-> analysis
                         (assoc-in [:scopes [] :signature-source] candidate-reader)
                         (assoc-in [:scopes [] :bindings candidate] (get-in analysis [:scopes [] :bindings address])))
            expressions {candidate (expressions address)}
            scopes (assoc scopes scope candidate-reader)
            receipt (type-expression/read-check analysis expressions scopes candidate nullable)
            validate (type-expression/build-check receipt)]
        (is (= 52 (validate 52)))
        (is (nil? (validate nil)))
        (is (thrown? clojure.lang.ExceptionInfo (validate #{})))
        (is (nil? (type-expression/read-check analysis (assoc-in expressions [candidate :op] :supplied)
                                              scopes candidate nullable))))
      (let [nullable (types/make-union [:null declared])
            reader (abi "sample" :matches-type? {:operand nullable :expected declared} :bool)
            getter (abi "core.collections" :get
                        '{:coll [:union :null [:list :any] [:map a :any] [:set :any]] :key :any :default :any} :any)
            candidate [scope (get-in reader [:argument-paths :operand])]
            key-address [child (get-in getter [:argument-paths :key])]
            target (:base-fn-id getter)
            scopes {scope reader child getter}
            analysis {:scopes {[] {:signature-source reader
                                   :bindings {candidate {:binding-id edge :expression {:kind :ref :fn-id target}
                                                         :reference {:mode :value :actual-type nullable}}}}
                               [edge] {:fn-id target :signature-source getter}}}
            expressions {candidate {:op :invoke :type nullable :binding-id edge :target-id target :scope child}
                         key-address {:op :literal :value :return}
                         [child (get-in getter [:argument-paths :default])] {:op :literal :value nil}}
            check (fn [exprs]
                    (let [receipt (type-expression/read-check analysis exprs scopes candidate nullable)]
                      (or (type-expression/build-check receipt) (validator/build receipt))))
            validate (check expressions)]
        (is (= 'b (validate 'b)))
        (is (nil? (validate nil)))
        (is (thrown? clojure.lang.ExceptionInfo (validate 52)))
        (is (thrown? clojure.lang.ExceptionInfo ((check (assoc-in expressions [key-address :value] :name)) 'b))))
      (let [projection (random-uuid)
            source [scope [(random-uuid)]]
            annotation (ids/fn-id "core.refinements" :type-expression)
            proof {:binding-id projection :address address :type-policy :accepted :asserted-type declared
                   :type-override-fn-id annotation
                   :policy-row {:id projection :fn-id root :scope-path [] :target-path (second address)
                                :type-override-fn-id annotation}}
            projected {:binding-id projection :expected-type declared
                       :expression {:kind :projection :scope scope :path (second source)}
                       :reference {:mode :projection :source source :actual-type declared}}
            analysis (-> analysis
                         (assoc-in [:scopes [] :fn-id] root)
                         (assoc-in [:scopes [] :bindings source] (get-in analysis [:scopes [] :bindings address]))
                         (assoc-in [:scopes [] :bindings address] projected)
                         (assoc-in [:scopes [] :metadata-proofs projection] proof))
            expressions {source (expressions address)
                         address {:op :read :type declared :source source}}
            validate (build analysis expressions scopes declared)]
        (is (= 52 (validate 52)))
        (is (nil? (build (assoc-in analysis [:scopes [] :metadata-proofs projection :policy-row :fn-id] (random-uuid))
                         expressions scopes declared)))
        (is (nil? (build (assoc-in analysis [:scopes [] :metadata-proofs projection :asserted-type] :keyword)
                         expressions scopes declared)))))))


(deftest json-encoding-retains-the-declared-type-expression
  (let [scope [(random-uuid) []]
        native (ids/fn-id "core.system" :to-json-string)
        path [(ids/slot-id native :data)]
        input-alias [(random-uuid)]
        data [scope path]
        source [scope input-alias]
        type-id (ids/fn-id "core.refinements" :type-expression)
        declared [:union :keyword :text [:list :any] [:map :keyword :any]]
        node {:signature-source {:base-fn-id native :argument-paths {:data path}
                                 :root-entry {:fn-id native :namespace "core.system" :name :to-json-string
                                              :args {:data :jsonb} :return :text :effects #{}}}
              :configured-contract {:fields [{:id (first path) :type-id type-id :type declared}
                                             {:id (first input-alias) :type-id type-id :type declared}]}
              :bindings {data {:expression {:kind :projection :scope scope :path input-alias}
                               :reference {:mode :projection :source source}}}}
        check (fn [model address]
                (type-expression/encoder-input? {:scopes {[] model}} address declared))]
    (is (check node data))
    (is (check node source))
    (is (not (check (assoc-in node [:signature-source :base-fn-id] (random-uuid)) data)))
    (is (not (check (assoc-in node [:configured-contract :fields 1 :type-id] (random-uuid)) source)))
    (is (not (check (assoc-in node [:bindings data :reference :source] data) source)))
    (is (= :text (validator/validate! declared :text)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! :jsonb :text)))))


(deftest archived-optional-type-input-preserves-nil-at-projections
  (let [owner (random-uuid)
        scope [owner []]
        slot (random-uuid)
        source [scope [slot]]
        reader [scope [(random-uuid)]]
        declared [:union :keyword :text [:list :any] [:map :keyword :any]]
        annotation (ids/fn-id "core.refinements" :type-expression)
        binding (ids/binding-id owner slot)
        proof {:binding-id binding :address source :type-policy :accepted :asserted-type declared
               :type-override-fn-id annotation
               :policy-row {:id binding :fn-id owner :scope-path [] :target-path [slot] :type-override-fn-id annotation}}
        frame {:fn-id owner
               :configured-contract {:fields [{:id slot :type declared :required false}]}
               :metadata-proofs {binding proof}
               :bindings {reader {:expression {:kind :projection :scope scope :path [slot]}
                                  :reference {:mode :projection :source source}}}}
        expressions {source {:op :supplied :type declared}
                     reader {:op :read :source source :type declared}}
        check #(type-expression/optional-read-type {:scopes {[] %1}} expressions {} %2 declared)
        expected (types/make-union [:null declared])]
    (is (= expected (check frame source) (check frame reader)))
    (is (nil? ((validator/build (check frame reader)) nil)))
    (is (thrown? clojure.lang.ExceptionInfo ((validator/build (check frame reader)) 7)))
    (is (nil? (check (assoc-in frame [:configured-contract :fields 0 :required] true) reader)))
    (is (nil? (check (assoc-in frame [:metadata-proofs binding :policy-row :fn-id] (random-uuid)) reader)))
    (is (nil? (check (assoc-in frame [:bindings reader :reference :source] reader) reader)))))


(deftest nullable-type-expression-through-generic-identity
  (let [declared [:union :keyword :text [:list :any] [:map :keyword :any]]
        expected (types/make-union [:null declared])
        root (random-uuid)
        edge (random-uuid)
        target (random-uuid)
        scope [root []]
        child [root [edge]]
        id (ids/fn-id "core.logic" :const)
        path [(ids/slot-id id :value)]
        address [scope path]
        reader {:base-fn-id id :argument-paths {:value path}
                :root-entry {:fn-id id :namespace "core.logic" :name :const :constructor-kind :reference :args '{:value a} :return 'a :effects #{}}}
        analysis {:scopes {[] {:signature-source reader
                               :bindings {address {:binding-id edge :expression {:kind :ref :fn-id target}
                                                   :reference {:mode :value :actual-type expected}}}}
                           [edge] {:fn-id target :signature {:return expected}}}}
        cell {:op :invoke :type :any :binding-id edge :target-id target :scope child}
        check #(type-expression/read-check %1 {address %2} {scope reader} address %3)]
    (binding [types/*type-aliases-override* (atom {:type-expression declared})]
      (is (= expected (check analysis cell expected)))
      (is (nil? (check analysis cell declared)))
      (is (nil? (check analysis (assoc cell :binding-id (random-uuid)) expected)))
      (is (nil? (check (assoc-in analysis [:scopes [edge] :signature :return] :any) cell expected)))
      (is (nil? (check (assoc-in analysis [:scopes [] :bindings address :reference :actual-type] :any) cell expected)))
      (is (nil? (check (assoc-in analysis [:scopes [] :signature-source :root-entry :effects] #{:db}) cell expected))))))
