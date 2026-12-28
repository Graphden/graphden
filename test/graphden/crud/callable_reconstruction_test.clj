(ns graphden.crud.callable-reconstruction-test
  "Pure stored-row reconstruction of callable overrides; no DB fixture."
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(deftest anonymous-callable-overrides-survive-each-binding-shape
  (doseq [shape [[:fn {:x :int} :int]
                 [:fn {} :int #{:db}]
                 [:fn {:x 'a} 'a #{:db} #{}]
                 [:fn {} :text #{} #{:browser-main}]
                 [:fn {} :text :any [:execution-var 'E]]]]
    (let [type-id (ids/anonymous-fn-id (ids/digest-hex "SHA-1" (pr-str shape)))
          field (random-uuid)
          target (random-uuid)
          ctx {:markers (shapes/markers-snapshot) :fns {type-id {:id type-id :constraint shape}}}
          base {:id (random-uuid) :fn-id (random-uuid) :scope-path [] :target-path [field]
                :type-override-fn-id type-id}]
      (doseq [attributes [{} {:expression-kind "ref" :ref-fn-id target}
                          {:expression-kind "value" :value-present true :value nil}]]
        (let [row (rows/normalize (merge base attributes))]
          (is (= (:ref-fn-id attributes) (:ref-fn-id row)))
          (is (= (types/resolve-alias shape) (:type (descriptor/resolve-descriptor ctx (:type-override-fn-id row))))))))))


(deftest anonymous-function-reference-keeps-identity-alongside-override
  (let [[target type-id] (repeatedly 2 random-uuid)
        shape [:fn {} [:secret :text] #{:db} [:execution-var 'E]]
        ctx {:markers (shapes/markers-snapshot) :fns {target {:id target} type-id {:id type-id :constraint shape}}}
        row (rows/normalize {:id (random-uuid) :fn-id (random-uuid) :target-path [(random-uuid)]
                             :scope-path [] :expression-kind "ref" :ref-fn-id target :type-override-fn-id type-id})
        actual (:type (descriptor/resolve-descriptor ctx (:type-override-fn-id row)))]
    (is (= target (:ref-fn-id row)))
    (is (= shape actual))
    (is (types/contains-secret? actual))))
