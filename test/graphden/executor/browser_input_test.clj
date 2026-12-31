(ns graphden.executor.browser-input-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-input :as input]
    [graphden.executor.source-contract :as contract]
    [graphden.packages.records.ids :as ids]))


(deftest browser-operations-require-the-complete-authorized-input
  (let [[owner parent field extra type-id] (repeatedly 5 random-uuid)
        row {:id owner :input-type-fn-id type-id :parent-ids [parent]}
        descriptor {:id type-id}
        id (random-uuid)
        edge {:id id :fn-id owner :expression-kind "value" :target-path [field]
              :scope-path [] :value-present true :value false}
        scoped (assoc edge :id (random-uuid) :scope-path [extra])
        graph {:fns [row] :bindings [(assoc edge :slot-id field)]}
        proof {:fields [field] :fingerprint (get (contract/fingerprints graph) owner)}
        installed {:fns {owner row type-id descriptor} :members {} :bindings {owner [edge scoped]}
                   :browser-inputs {owner proof}}
        collect (fn [auth inputs]
                  (input/collect installed [row] auth
                                 (fn [entity requested]
                                   (is (= [:fn #{type-id}] [entity requested]))
                                   [descriptor])
                                 (fn [entity _]
                                   (case entity :input-binding inputs :fn-slot []))))]
    (is (= [[] (:bindings graph) []] (collect (constantly nil) [edge scoped])))
    (is (= graph (input/check! installed graph)))
    (doseq [changed [[edge] [scoped edge edge] [(assoc edge :value true) scoped]
                     [edge (assoc scoped :scope-path [])]]]
      (is (thrown? clojure.lang.ExceptionInfo (collect (constantly nil) changed))))
    (is (thrown? clojure.lang.ExceptionInfo (collect (constantly :bare-type) [edge scoped])))
    (is (thrown? clojure.lang.ExceptionInfo (input/check! installed (assoc-in graph [:bindings 0 :value] true))))
    (is (thrown? clojure.lang.ExceptionInfo (input/check! (dissoc installed :browser-inputs) graph)))))


(deftest direct-expression-requires-an-unambiguous-root-address
  (let [owner (random-uuid) field (random-uuid)
        row {:id (random-uuid) :fn-id owner :target-path [field]}
        lookup (fn [rows] (#'input/expression {} {[owner [field]] rows} owner field))]
    (is (thrown? clojure.lang.ExceptionInfo (lookup [])))
    (is (thrown? clojure.lang.ExceptionInfo (lookup [row (assoc row :id (random-uuid))])))))


(deftest constructor-order-and-typed-projections-are-preserved
  (let [[owner field source] (repeatedly 3 random-uuid)
        id (ids/binding-id owner field)
        builder (ids/uuid-v5 id "list-builder")
        edge {:id id :fn-id owner :target-path [field]}
        argument (ids/binding-list-item-id id 0)
        projected (ids/binding-list-item-id id 1)
        installed {:fns {builder {:constraint ["graphden.input/list-constructor/2" (str owner) (str field)
                                               nil nil [true false]]}}
                   :slots {source {:name "provider" :type-fn-id (:text (ids/primitive-fn-ids))}}}
        item {:fn-id builder :expression-kind "value" :value "a"}
        projection {:fn-id owner :scope-path [id] :expression-kind "projection" :projection-path [source]}
        lower #(#'input/ordered-items installed {argument item} {projected %} edge builder)]
    (is (= ["a" {:as :provider :type :text}] (mapv :value (lower projection))))
    (is (thrown? clojure.lang.ExceptionInfo (lower (assoc projection :scope-path []))))
    (is (thrown? clojure.lang.ExceptionInfo (lower (assoc projection :fn-id builder))))))


(deftest projected-source-identity-and-storage-address-must-agree
  (let [[owner field inherited] (repeatedly 3 random-uuid)
        id (ids/binding-id owner field)
        row {:id id :fn-id owner :scope-path [] :target-path [inherited] :expression-kind "ref" :ref-fn-id (random-uuid)}
        resolve-edge (fn [edge writers] (#'input/expression {id edge} {[owner [field]] writers} owner field))]
    (is (= (assoc row :slot-id field) (resolve-edge row [])))
    (is (thrown? clojure.lang.ExceptionInfo (resolve-edge row [(assoc row :id (random-uuid))])))
    (is (thrown? clojure.lang.ExceptionInfo (resolve-edge (assoc row :scope-path [(random-uuid)]) [])))
    (is (thrown? clojure.lang.ExceptionInfo (resolve-edge (assoc row :fn-id (random-uuid)) [])))))
