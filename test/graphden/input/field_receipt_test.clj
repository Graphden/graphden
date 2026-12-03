(ns graphden.input.field-receipt-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.test-infra.input-rows :as stored]
    [graphden.types.field-receipt :as receipt]))


(defn- graph
  [schema]
  (let [owner (random-uuid) field (random-uuid) member (random-uuid)
        seq-id (ids/primitive-fn-id :sequence)
        rows [{:kind :fn :id owner :parent-ids [] :constraint [receipt/tag [[(str field) (str seq-id) (str member) 0 schema]]]}
              {:kind :slot :id field :name "items" :type-fn-id seq-id :required true}
              {:kind :fn-slot :id member :fn-id owner :slot-id field :position 0}]]
    {:owner owner :rows rows :context (stored/collect rows owner (constantly nil))}))


(defn- failure
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(defn- ordinary-type
  [ctx owner]
  (records/stored-type-ref owner {:fn-by-id (:fns ctx) :slot-by-id (:fields ctx) :slots-by-fn (:members ctx)}))


(deftest both-type-readers-refuse-malformed-receipt-schemas
  (doseq [schema [[:list :text :int] [:list] [:map :text] [:refine :int] [:list [:fn :int :text]] :sequence]]
    (let [owner (random-uuid) field (random-uuid) member (random-uuid)
          ctx (context/build-context
                {:fns {owner {:id owner :parent-ids [] :constraint [receipt/tag [[(str field) (str (ids/primitive-fn-id :sequence)) (str member) 0 schema]]]}}
                 :fields {field {:id field :name "items" :type-fn-id (ids/primitive-fn-id :sequence)}}
                 :members {owner [{:id member :fn-id owner :slot-id field :position 0}]}})]
      (is (= :invalid-field-type-receipt (failure #(descriptor/resolve-descriptor ctx owner))))
      (is (= :invalid-field-type-receipt (failure #(ordinary-type ctx owner)))))))


(deftest nominal-receipt-dependencies-use-the-authorized-bounded-reader
  (let [target (random-uuid)
        owner (random-uuid) field (random-uuid) member (random-uuid)
        rows [{:kind :fn :id owner :parent-ids []
               :constraint [receipt/tag [[(str field) (str (ids/primitive-fn-id :sequence)) (str member) 0
                                          [:list [:graphden.input/nominal (str target)]]]]]}
              {:kind :slot :id field :name "items" :type-fn-id (ids/primitive-fn-id :sequence)}
              {:kind :fn-slot :id member :fn-id owner :slot-id field :position 0}
              {:kind :fn :id target :parent-ids [] :constraint [:union :text :null]}]
        ctx (stored/collect rows owner (constantly nil))]
    (is (= {:items [:list [:union :null :text]]} (:type (descriptor/resolve-descriptor ctx owner))))
    (is (= {:items [:list [:union :text :null]]} (ordinary-type ctx owner)))
    (is (= :missing-stored-input-dependency
           (failure #(stored/collect (pop rows) owner (constantly nil)))))
    (is (= :input-source-interface-only
           (failure #(stored/collect rows owner (fn [row] (when (= target (:id row)) :interface))))))))


(deftest expanded-nominal-schemas-are-validated-and-receipts-have-a-node-budget
  (let [{:keys [owner context]} (graph [:list :text])
        target (random-uuid)
        ctx (-> context
                (assoc-in [:fns owner :constraint 1 0 4] [:list [:graphden.input/nominal (str target)]])
                (assoc-in [:fns target] {:id target :constraint [:list :text :int]}))]
    (is (some? (failure #(descriptor/resolve-descriptor ctx owner))))
    (is (= :invalid-field-type-receipt (failure #(ordinary-type ctx owner)))))
  (let [schema (into [:union] (repeat 9000 :text))]
    (is (= :field-type-receipt-budget
           (failure #(receipt/entries [receipt/tag [[(str (random-uuid)) (str (ids/primitive-fn-id :any)) (str (random-uuid)) 0 schema]]]))))))
