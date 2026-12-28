(ns ^:serial graphden.input.installed-execution-test
  "Exercise actual package implementations with authored structured inputs."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.test-infra.native-packages :as packages]
    [graphden.types.core :as types]))


(use-fixtures :each
  (fn [run]
    (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
              registry/*per-org-rich-override* (atom {})
              types/*type-aliases-override* (atom {})]
      (run))))


(def ^:private implementations (delay (:base-fn-defs (packages/load-native ["core"]))))


(defn- programs
  [module labels forms]
  (let [{module-name :namespace :keys [fns]} (packages/module-source "core" module)
        base-forms (filterv #(labels (:name %)) fns)
        natives (select-keys @implementations labels)
        {:keys [source stored]} (fixtures/fixture module-name (into base-forms forms) :entry natives)]
    [source stored]))


(deftest references-preserve-false-and-assert-on-nil
  (doseq [value [nil false true "ok" 0]]
    (doseq [program (programs "logic" #{:assert-some :const}
                              [{:name :supply :parent :const :bind {:value [:value value]}}
                               {:name :entry :parent :assert-some :bind {:value [:ref :supply]}}])]
      (let [result (fixtures/observe program {})]
        (if (nil? value)
          (is (= :execution-error/nil-assertion (:type result)))
          (is (= {:value value} result)))))))


(deftest only-the-selected-arm-is-evaluated
  (doseq [program (programs "logic" #{:if :assert-some}
                            [{:name :fail :parent :assert-some :bind {:value [:value nil]}}
                             {:name :entry :parent :if :bind {:then [:value false] :else [:ref :fail]}}])]
    (is (= {:value false} (fixtures/observe program {:test true})))
    (is (= :execution-error/nil-assertion (:type (fixtures/observe program {:test false}))))))


(deftest distinct-references-to-one-base-keep-their-values
  (doseq [program (programs "logic" #{:if :const}
                            [{:name :left :parent :const :bind {:value [:value "left"]}}
                             {:name :right :parent :const :bind {:value [:value "right"]}}
                             {:name :entry :parent :if :bind {:then [:ref :left] :else [:ref :right]}}])]
    (doseq [[test expected] [[true "left"] [false "right"] [true "left"]]]
      (is (= {:value expected} (fixtures/observe program {:test test}))))))


(deftest generic-fallback-reads-the-correct-reference
  (doseq [value [false nil "present" 0]]
    (doseq [program (programs "logic" #{:coalesce :const}
                              [{:name :candidate :parent :const :bind {:value [:value value]}}
                               {:name :fallback :parent :const :bind {:value [:value "fallback"]}}
                               {:name :entry :parent :coalesce
                                :bind {:value [:ref :candidate] :default [:ref :fallback]}}])]
      (is (= {:value (or value "fallback")} (fixtures/observe program {}))))))


(deftest ordered-list-operands-are-independent
  (doseq [program (programs "collections" #{:zipmap}
                            [{:name :entry :parent :zipmap
                              :bind {:keys [:list-builder {:tail :closed :items [[:value :a] [:value :b] [:value :c]]}]
                                     :vals [:list-builder {:tail :closed :items [[:value false] [:value nil]]}]}}])]
    (is (= {:value {:a false :b nil}} (fixtures/observe program {})))))


(deftest keyword-map-lookup-distinguishes-absence-from-a-null-value
  (doseq [program (programs "collections" #{:get}
                            [{:name :entry :parent :get
                              :bind {:coll [:value {:first nil :second false}] :default [:value "missing"]}}])]
    (doseq [[key expected] [[:first nil] [:second false] [:other "missing"]]]
      (is (= {:value expected} (fixtures/observe program {:key key}))))))


(deftest native-arguments-are-validated-before-execution
  (doseq [program (programs "arithmetic" #{:floor} [{:name :entry :parent :floor}])]
    (doseq [[number expected] [[3.2 3] [-1.2 -2] [0 0]]]
      (is (= {:value expected} (fixtures/observe program {:number number}))))
    (is (= :unknown-input-field (:code (fixtures/observe program {:value 1}))))))


(deftest bound-fields-cannot-be-overridden-by-callers
  (doseq [program (programs "arithmetic" #{:floor}
                            [{:name :entry :parent :floor :bind {:number [:value 8.75]}}])]
    (is (= {:value 8} (fixtures/observe program {})))
    (is (= :unknown-input-field (:code (fixtures/observe program {:number 42}))))))


(deftest independent-fallback-types-survive-storage
  (doseq [[value fallback expected type] [[42 "fallback" 42 [:union :int :text]]
                                          [nil false false :bool]
                                          [false "fallback" "fallback" [:union :bool :text]]
                                          [nil nil nil :null]]
          program (programs "logic" #{:coalesce}
                            [{:name :entry :parent :coalesce
                              :bind {:value [:value value] :default [:value fallback]}}])]
    (is (= type (get-in program [:analysis :scopes [] :signature :return])))
    (is (= {:value expected} (fixtures/observe program {})))))


(deftest dictionary-operands-keep-independent-keys-and-order
  (doseq [program (programs "collections" #{:merge}
                            [{:name :entry :parent :merge
                              :bind {:maps [:list-builder {:tail :closed
                                                           :items [[:value {:flag true}] [:value nil]
                                                                   [:value {"text" 42}] [:value {:flag false}]]}]}}])]
    (is (= {:value {:flag false "text" 42}} (fixtures/observe program {})))))


(deftest native-lazy-lists-select-branch-and-final-results
  (doseq [[module label port values expected]
          [["logic" :cond :clauses [false 1 true false] false]
           ["concurrency" :do :steps [nil false 3] 3]]
          program (programs module #{label}
                            [{:name :entry :parent label
                              :bind {port [:list-builder {:tail :closed :items (mapv #(vector :value %) values)}]}}])]
    (is (= {:value expected} (fixtures/observe program {})))))


(deftest native-callbacks-read-their-own-parameters-on-every-invocation
  (doseq [[label port result f expected] [[:map :func :int inc [2 3 4]] [:filter :pred :bool odd? [1 3]]]]
    (let [{module-name :namespace :keys [fns]} (packages/module-source "core" "hof")
          forms [(first (filter #(= label (:name %)) fns))
                 {:name :step :input {:item :int} :return-type result :effects #{}}
                 {:name :entry :parent label
                  :bind {port [:ref :step] :coll [:value [1 2 3]]}}]
          observed (atom [])
          step (fn [args _]
                 (let [item (runtime/resolve-arg args :item)]
                   (swap! observed conj item)
                   (f item)))
          {:keys [source stored]} (fixtures/fixture module-name forms :entry {label (@implementations label) :step step})]
      (doseq [program [source stored]]
        (reset! observed [])
        (is (= {:value expected} (fixtures/observe program {})))
        (is (= [1 2 3] @observed))))))
