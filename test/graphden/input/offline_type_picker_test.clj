(ns graphden.input.offline-type-picker-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-type-picker :as picker]
    [graphden.packages.records.ids :as ids]))


(deftest the-filter-captures-the-guarded-type-only-on-the-success-edge
  (let [app (partial ids/fn-id "app.editor")
        crud (partial ids/fn-id "web.crud")
        rows (app :_cto-rows)
        valid (app :_cto-expected-ok?)
        decoded (app :_cto-expected)
        owner (random-uuid)
        condition (ids/fn-id "core.logic" :if)
        present (ids/fn-id "core.logic" :some?)
        slot (ids/slot-id (crud :subtype?) :expected)
        ref-row (fn [id port callee]
                  (let [binding (ids/binding-id id port)]
                    [binding {:id binding :fn-id id :target-path [port] :scope-path []
                              :ref-fn-id callee :expression-kind "ref"}]))
        [check-id check] (ref-row valid (ids/slot-id present :value) decoded)
        idx {:fns {owner {:parent-ids [(crud :compatible-type-names)]}
                   rows {:parent-ids [condition]} valid {:parent-ids [present]}}
             :fields {slot {:type-fn-id (ids/fn-id "core.refinements" :type-expression)}}
             :by-id (into {} [[check-id check]
                              (ref-row rows (ids/slot-id condition :test) valid)
                              (ref-row rows (ids/slot-id condition :then) owner)
                              (ref-row owner slot decoded)])}
        guarded? #(#'picker/guarded? % owner)]
    (is (guarded? idx))
    (is (not (guarded? (assoc-in idx [:by-id check-id :ref-fn-id] (random-uuid)))))
    (is (not (guarded? (assoc-in idx [:fns valid :parent-ids] [(ids/fn-id "core.logic" :nil?)]))))
    (is (not (guarded? (update idx :by-id conj (ref-row rows (ids/slot-id condition :else) owner)))))
    (is (not (guarded? (assoc-in idx [:by-id check-id :scope-path] [(random-uuid)]))))))
