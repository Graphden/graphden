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
        signature {:base-fn-id id :root-entry {:fn-id id :name :if :namespace "core.logic" :args args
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
      (is (thrown? clojure.lang.ExceptionInfo (guard {:nodes [(Object.)]}))))))
