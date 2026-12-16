(ns graphden.input.candidate-effects-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-input :as callback]
    [graphden.input.offline-candidate-effects :as effects]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(deftest only-the-matching-picker-projection-admits-a-set
  (let [id (ids/fn-id "web.crud" :_anon-dedc8cf580e5e1fc)
        native (ids/fn-id "core.hof" :every?)
        scope [id []]
        source [scope [(ids/slot-id id :allowed-effects)]]
        pred [scope [(ids/slot-id native :pred)]]
        args '{:pred [:union [:fn {:item a} :any #{} :unknown] [:set :any]]
               :coll [:union :null [:list a] [:set a]]}
        abi {:target-id id :base-fn-id native
             :root-entry {:fn-id native :namespace "core.hof" :name :every? :args args :return :bool :effects #{}}
             :argument-paths (into {} (map #(vector % [(ids/slot-id native %)])) (keys args))}
        analysis {:scopes {[] {:fn-id id :signature-source abi
                               :bindings {pred {:reference {:source source} :expected-type (:pred args)}}}}}
        domain #(callback/effect-set-domain % {scope abi} source (:pred args))
        check (validator/build (domain analysis))]
    (is (= #{:db nil} (check #{:db nil})))
    (doseq [v [nil [:db] #{"db"} identity]]
      (is (thrown? clojure.lang.ExceptionInfo (check v))))
    (doseq [path [[:fn-id] [:signature-source :base-fn-id] [:bindings pred :reference :source]
                  [:bindings pred :expected-type]]]
      (is (nil? (domain (assoc-in analysis (into [:scopes []] path) (random-uuid))))))))


(deftest pin-a-type-operand-only-when-the-version-has-the-same-expression
  (let [row {:id (random-uuid) :fn-id (random-uuid) :scope-path [] :target-path [(random-uuid)]
             :expression-kind "value" :value-present true :value :fn-ref}
        copy (assoc row :id (random-uuid) :input-binding-id (:id row))
        plan {:additions {:input-binding [row] :input-binding-version [copy]}}
        after (:additions (#'effects/pin plan row))]
    (is (= (ids/fn-id "core.refinements" :type-expression)
           (get-in after [:input-binding 0 :type-override-fn-id])
           (get-in after [:input-binding-version 0 :type-override-fn-id])))
    (doseq [[k v] [[:type-override-fn-id (random-uuid)] [:value :other] [:value-present false] [:target-path []]]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'effects/pin (assoc-in plan [:additions :input-binding-version 0 k] v) row))))))
