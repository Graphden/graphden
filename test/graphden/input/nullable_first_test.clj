(ns graphden.input.nullable-first-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.nominal :as nominal]))


(deftest nullable-first-preserves-original-vector-contributions
  (let [current (first (fixtures/declarations "packages/core/collections/fns.edn" #{:first}))
        previous (assoc-in current [:args :coll :type] '[:list a])
        parent (ids/fn-id "core.collections" :first)
        slot (ids/slot-id parent :coll)
        child {:name :take-first :namespace "fixture" :parent :first :args {:coll [{:value false} {:value 7}]}}
        rows (fn [native] (parse/parse-module [native child] {}))
        physical #(filterv (fn [r] (#{:slot :fn-slot :binding :binding-list-item} (:kind r))) %)
        original (rows previous)
        corrected (rows current)]
    (is (= '[:union :null [:list a]] (get-in current [:args :coll :type])))
    (is (= (physical original) (physical corrected)))
    (is (= 2 (count (filter #(= :binding-list-item (:kind %)) corrected))))
    (is (= [history/tag (str slot)] (history/token (some #(when (= slot (:id %)) %) corrected))))
    (is (nil? (history/vector-binding-type (random-uuid) '[:union :null [:list a]])))
    (let [impl (get-in @fixtures/web-base-definitions [:first :impl])]
      (doseq [[xs head] [[nil nil] [[] nil] [[false 7] false] [[nil 7] nil] [[42] 42]]]
        (is (= head (impl {:coll xs} {})))))))


(deftest subtype-probe-retains-the-nominal-operand-and-the-native-result
  (let [source (first (fixtures/declarations "packages/web/crud-types/fns.edn" #{:subtype?}))
        owner (ids/fn-id "web.crud" :subtype?)
        operand (ids/slot-id owner :candidate)
        revision (history/resolve-token [history/tag (str operand)])
        type-expression (ids/fn-id "core.refinements" :type-expression)
        impl (get-in @fixtures/web-base-definitions [:subtype? :impl])]
    (is (= :type-expression (:before revision) (get-in source [:args :expected :type])))
    (is (= [:union :null :type-expression] (:after revision) (get-in source [:args :candidate :type])))
    (is (= #{type-expression} (nominal/references {:constraint (history/logical-body revision)})))
    (is (false? (impl {:candidate nil :expected :text} {})))
    (is (true? (impl {:candidate nil :expected :any} {})))
    (is (true? (impl {:candidate :text :expected :text} {})))))


(deftest nullable-collection-port-revisions-preserve-alias-rows-and-older-receipts
  (let [every-id (ids/slot-id (ids/fn-id "core.hof" :every?) :coll)
        older [history/tag (str every-id)]
        current (conj older 2)]
    (is (= '[:union [:list a] [:set a]] (:after (history/resolve-token older))))
    (is (= '[:union :null [:list a] [:set a]] (:after (history/resolve-token current))))
    (is (nil? (history/revision {})))
    (doseq [[name arg empty-result] [[:map :func ()] [:filter :pred ()] [:sort-by :key-fn []] [:group-by :key-fn {}] [:every? :pred true]]]
      (let [form (first (fixtures/declarations "packages/core/hof/fns.edn" #{name}))
            before (assoc-in form [:args :coll :type] '[:list a])
            child {:name :caller :namespace "fixture" :parent name :args {:coll {:as :items}}}
            physical (fn [native] (into #{} (filter #(#{:slot :binding :fn-slot} (:kind %))) (parse/parse-module [native child] {})))
            callback (fn [_] (throw (ex-info "Unexpected callback for an empty collection" {})))
            invoke (get-in @fixtures/web-base-definitions [name :impl])]
        (is (= (physical before) (physical form)))
        (is (= empty-result (invoke {arg callback :coll nil} {})))))))
