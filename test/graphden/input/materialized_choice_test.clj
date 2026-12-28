(ns graphden.input.materialized-choice-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.materialized-choice :as choice]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator]))


(deftest every-conditional-branch-must-prove-its-collection-values
  (let [root (random-uuid) edge (random-uuid) target (random-uuid)
        source [[root []] [(random-uuid)]] child [root [edge]]
        id (ids/fn-id "core.logic" :if)
        args '{:test :any :then a :else b}
        paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))
        signature {:base-fn-id id :root-entry {:fn-id id :name :if :namespace "core.logic" :control-op :choose :args args
                                               :return '[:union a b] :effects #{}}
                   :argument-paths paths}
        domain (types/make-union [{:nodes [:list :jsonb]} {:ok :bool}])
        binding {:address source :binding-id edge :expression {:kind :ref :fn-id target}
                 :expected-type domain :reference {:mode :value :actual-type domain}}
        analysis {:scopes {[] {:bindings {source binding}}
                           [edge] {:fn-id target :signature-source signature :signature {:return domain}}}}
        then [child (paths :then)] else [child (paths :else)]
        expr {source {:op :invoke :binding-id edge :target-id target :scope child :type domain}
              then {:op :literal :value {:nodes [{:id "n"}]}}
              else {:op :literal :value {:ok false}}}
        accept #(choice/result-type analysis % {child signature} source domain)
        lazy-nodes (lazy-seq (throw (AssertionError. "Inspected a lazy node")))]
    (is (= domain (accept expr)))
    (is (nil? (accept (assoc-in expr [then :value :nodes] lazy-nodes))))
    (is (nil? (accept (assoc-in expr [else :value :nodes] lazy-nodes))))
    (is (nil? (accept (assoc expr then {:op :supplied :type {:nodes [:list :jsonb]}}))))
    (is (nil? (accept (assoc-in expr [source :binding-id] (random-uuid)))))
    (let [guard (validator/build domain)]
      (is (= {:ok false} (guard {:ok false})))
      (is (= {:nodes [{}]} (guard {:nodes [{}]})))
      (is (thrown? clojure.lang.ExceptionInfo (guard {:nodes [(Object.)]}))))
    (let [record {:headers [:map :text :text]}
          graph (-> analysis
                    (assoc-in [:scopes [] :bindings source :expected-type] record)
                    (assoc-in [:scopes [] :bindings source :reference :actual-type] record)
                    (assoc-in [:scopes [edge] :signature :return] record))
          cells (-> expr
                    (assoc-in [source :type] record)
                    (assoc-in [then :value] {:headers {"content-type" "text/plain"}})
                    (assoc-in [else :value] {:headers {}}))
          prove #(choice/result-type graph % {child signature} source record)]
      (is (= record (prove cells)))
      (is (nil? (prove (assoc-in cells [then :value :headers] lazy-nodes)))))))


(deftest a-native-sort-result-keeps-its-checked-list-guard
  (let [[root target edge field] (repeatedly 4 random-uuid)
        source [[root []] [field]]
        child [root [edge]]
        sort-id (ids/fn-id "core.collections" :sort)
        domain [:list :text]
        signature {:base-fn-id sort-id
                   :root-entry {:fn-id sort-id :namespace "core.collections" :name :sort
                                :args '{:coll [:union [:list a] [:set a]]} :return '[:list a] :effects #{}}
                   :argument-paths {:coll [(ids/slot-id sort-id :coll)]}}
        binding {:binding-id edge :expression {:kind :ref :fn-id target}
                 :expected-type domain :reference {:mode :value :actual-type domain}}
        analysis {:scopes {[] {:bindings {source binding}}
                           [edge] {:fn-id target :signature-source signature :signature {:return domain}}}}
        expressions {source {:op :invoke :binding-id edge :target-id target :scope child :type domain}}
        prove (fn [model scopes]
                (choice/realized-list-type model expressions scopes source domain))]
    (is (= domain (prove analysis {child signature})))
    (is (nil? (prove (assoc-in analysis [:scopes [] :bindings source :reference :actual-type] [:list :any])
                     {child signature})))
    (is (nil? (prove analysis {child (assoc-in signature [:root-entry :effects] #{:db})})))
    (let [carrier [:union [:list :text] [:set :text]]
          broad [:list :any]
          scopes {child signature}
          typed-expressions (assoc-in expressions [source :type] carrier)
          typed-analysis (-> analysis
                             (assoc-in [:scopes [] :bindings source :expected-type] carrier)
                             (assoc-in [:scopes [] :bindings source :reference :actual-type] broad)
                             (assoc-in [:scopes [edge] :signature :return] broad))]
      (is (= domain (choice/realized-list-type typed-analysis typed-expressions scopes source carrier)))
      (is (nil? (choice/realized-list-type typed-analysis typed-expressions scopes source :any))))
    (let [reader [[root []] [(random-uuid)]]
          projection {:kind :projection :scope (first source) :path (second source)}
          binding-path [:scopes [] :bindings reader]
          model (assoc-in analysis binding-path
                          {:expression projection :expected-type domain
                           :reference {:mode :projection :source source :actual-type [:list :any]}})
          cells (assoc expressions reader {:op :read :source source :type domain})
          prove #(choice/realized-list-type % cells {child signature} reader domain)]
      (is (= domain (prove model)))
      (is (nil? (prove (assoc-in model (into binding-path [:reference :source]) reader))))
      (is (nil? (prove (assoc-in model [:scopes [edge] :signature :return] [:list :any])))))))


(deftest fold-validates-only-proven-materialized-results
  (let [[root use-fold fold use-step step field] (repeatedly 6 random-uuid)
        root-scope [root []]
        fold-scope [root [use-fold]]
        step-scope [root [use-fold use-step]]
        source [root-scope [field]]
        native (fn [module name args result]
                 (let [id (ids/fn-id module name)]
                   {:base-fn-id id :root-entry {:fn-id id :namespace module :name name
                                                :args args :return result :effects #{}}
                    :argument-paths (into {} (map #(vector % [(ids/slot-id id %)])) (keys args))}))
        fold-abi (assoc-in (native "core.hof" :reduce '{:func [:fn {:pair [:list :any]} a #{} :unknown] :init a :coll [:list b]} 'a) [:root-entry :collection-op] :fold-items)
        step-abi (assoc-in (native "core.logic" :const '{:value a} 'a) [:root-entry :constructor-kind] :reference)
        init [fold-scope (get-in fold-abi [:argument-paths :init])]
        reducer [fold-scope (get-in fold-abi [:argument-paths :func])]
        step-value [step-scope (get-in step-abi [:argument-paths :value])]
        item-type [:union :keyword :null]
        expected (types/make-union [{:missing [:list item-type]} {:ok :bool}])
        invoke {:op :invoke :binding-id use-fold :target-id fold :scope fold-scope :type expected}
        expressions {source invoke
                     init {:op :literal :value {:missing [:dependency]}}
                     reducer {:op :closure :binding-id use-step :target-id step :scope step-scope}
                     step-value {:op :literal :value {:ok false}}}
        analysis {:scopes {[] {:bindings {source {:binding-id use-fold :expected-type expected
                                                  :expression {:kind :ref :fn-id fold}
                                                  :reference {:mode :value :actual-type expected}}}}
                           [use-fold] {:fn-id fold :signature-source fold-abi :signature {:return expected}
                                       :bindings {reducer {:binding-id use-step :expression {:kind :ref :fn-id step}}}}
                           [use-fold use-step] {:fn-id step :signature-source step-abi}}}
        scopes {fold-scope fold-abi step-scope step-abi}
        prove (fn [cells] (choice/result-type analysis cells scopes source expected))
        unrealized (lazy-seq (throw (AssertionError. "Forced a lazy field")))]
    (is (= expected (prove expressions)))
    (is (nil? (prove (assoc-in expressions [init :value :missing] unrealized))))
    (is (nil? (prove (assoc-in expressions [step-value :value :missing] unrealized))))
    (is (nil? (prove (assoc-in expressions [reducer :op] :supplied))))
    (is (nil? (choice/result-type analysis expressions
                                  (assoc-in scopes [fold-scope :root-entry :effects] #{:db})
                                  source expected)))
    (let [call-abi (assoc-in (native "core.system" :call '{:func [:fn {:arg a} b :any :unknown] :arg a} 'b) [:root-entry :control-op] :apply-one)
          callee [fold-scope (get-in call-abi [:argument-paths :func])]
          graph (-> analysis
                    (assoc-in [:scopes [use-fold] :signature-source] call-abi)
                    (assoc-in [:scopes [use-fold] :bindings] {callee (get-in analysis [:scopes [use-fold] :bindings reducer])})
                    (assoc-in [:scopes [use-fold use-step] :signature :return] expected))
          cells (-> expressions (dissoc init reducer) (assoc callee (expressions reducer)))
          prove-call #(choice/result-type graph % (assoc scopes fold-scope call-abi) source expected)]
      (is (= expected (prove-call cells)))
      (is (nil? (prove-call (assoc-in cells [callee :op] :supplied))))
      (is (nil? (prove-call (assoc-in cells [step-value :value :missing] unrealized)))))
    (let [[seed-fn use-seed seed-slot] (repeatedly 3 random-uuid)
          slot [seed-slot]
          seed [fold-scope slot]
          seed-scope [root [use-fold use-seed]]
          seed-value [seed-scope (get-in step-abi [:argument-paths :value])]
          seed-type {:missing [:list item-type]}
          step-type {:ok :bool}
          graph (-> analysis
                    (assoc :dependencies [{:from source :to fold-scope :mode :value}])
                    (assoc-in [:scopes [use-fold] :bindings init]
                              {:expected-type step-type
                               :reference {:mode :projection :source seed}
                               :expression {:kind :projection :scope fold-scope :path slot}})
                    (assoc-in [:scopes [use-fold] :bindings seed]
                              {:binding-id use-seed :expression {:kind :ref :fn-id seed-fn}
                               :reference {:mode :value}})
                    (assoc-in [:scopes [use-fold use-step] :signature :return] step-type)
                    (assoc-in [:scopes [use-fold use-seed]]
                              {:fn-id seed-fn :signature-source step-abi :signature {:return seed-type}}))
          cells (-> expressions
                    (assoc-in [source :type] :any)
                    (assoc init {:op :read :type step-type :source seed}
                           seed {:op :invoke :type step-type :binding-id use-seed :target-id seed-fn :scope seed-scope}
                           seed-value {:op :literal :value {:missing [:dependency]}}))
          prove-seed (fn [expr at] (choice/fold-seed-type graph expr (assoc scopes seed-scope step-abi) at step-type))]
      (is (= seed-type (prove-seed cells init) (prove-seed cells seed)))
      (is (nil? (prove-seed (assoc-in cells [seed-value :value :missing] unrealized) init)))
      (is (nil? (prove-seed (assoc-in cells [init :nil-when-absent?] true) init)))
      (is (nil? (prove-seed cells reducer))))))
