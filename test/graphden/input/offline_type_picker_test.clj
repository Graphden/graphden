(ns graphden.input.offline-type-picker-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.offline-type-picker :as picker]
    [graphden.input.type-expression-abi :as expression]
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


(deftest option-attributes-consume-the-positional-item
  (let [owner (random-uuid)
        via (random-uuid)
        local {:fn-id owner :uses [] :slot-id (random-uuid) :name :item}
        attr {:fn-id (random-uuid) :uses [via] :slot-id (random-uuid) :name :item}
        project (partial #'picker/option-reader owner)
        reader (project [attr local])]
    (is (= [[via] [(:slot-id attr)] [] [(:slot-id local)]]
           (mapv reader [:scope-path :target-path :projection-scope-path :projection-path])))
    (doseq [sites [[local] [local attr attr] [local (assoc attr :name :value)]
                   [local (assoc attr :callbacks [[via]])] [local (assoc attr :uses [via via])]
                   [(assoc local :fn-id (random-uuid)) attr]]]
      (is (thrown? clojure.lang.ExceptionInfo (project sites))))))


(deftest only-the-optional-candidate-with-both-nullable-branches-can-be-missing
  (let [app (partial ids/fn-id "app.editor")
        owner (app :_partial-fpi-reason)
        field @#'expression/picker-candidate
        address [[owner []] [field]]
        expected [:union :keyword :text [:list :any] [:map :keyword :any]]
        actual (conj expected :null)
        child [owner [:if]]
        producer (fn [id] {:fn-id (app id) :signature {:return actual}})
        scopes {child {:argument-paths {:test [:test] :then [:then] :else [:else]}}}
        analysis {:scopes {[] {:fn-id owner
                               :configured-contract {:fields [{:id field :required false :type expected
                                                               :type-id (ids/fn-id "core.refinements" :type-expression)}]}
                               :bindings {address {:origin-fn-id owner :asserted-read-type expected
                                                   :reference {:actual-type actual}}}}
                           [:if] (producer :_partial-fpi-candidate)
                           [:test] (producer :_partial-fpi-expected-callable?)
                           [:then] (producer :_partial-fpi-candidate-signature)
                           [:else] (producer :_partial-fpi-candidate-return)}}
        check #(#'expression/picker-result % {} scopes address expected)]
    (with-redefs [domain/value-scope (fn [_ _ at] (if (= address at) child [owner (second at)]))
                  domain/native? (constantly true)]
      (is (= actual (check analysis)))
      (is (nil? (check (assoc-in analysis [:scopes [:else] :signature :return] expected))))
      (is (nil? (check (assoc-in analysis [:scopes [:then] :fn-id] (random-uuid)))))
      (is (nil? (check (assoc-in analysis [:scopes [] :configured-contract :fields 0 :required] true)))))))
