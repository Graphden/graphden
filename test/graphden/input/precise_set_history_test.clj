(ns graphden.input.precise-set-history-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.precise-storage :as precise]
    [graphden.input.source-package-fixtures :as fixtures]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]))


(deftest historical-narrowing-requires-the-actual-slot-and-branch-receipt
  (let [corrected (first (fixtures/declarations "packages/core/collections/fns.edn" #{:contains?}))
        previous (assoc-in corrected [:args :coll]
                           {:type '[:union :null [:map a :any] [:list :any]] :description "Collection to test. Nil treated as empty."})
        owner (ids/fn-id "core.collections" :contains?)
        field (ids/slot-id owner :coll)
        physical #(some (fn [row] (when (= field (:id row)) row)) (parse/parse-module [%] {}))
        old (physical previous)
        current (physical corrected)
        membership (ids/fn-slot-id owner field)
        member {:id membership :fn-id owner :slot-id field :position 0}
        token (history/token current)
        field-id #(records/resolve-type-ref % {})
        input {:id owner :constraint [receipt/tag [[(str field) (str (:type-fn-id old)) (str membership) 0 token]]]}
        read-fields (fn [input rows]
                      (receipt/checked input [member] rows field-id))]
    (is (= old current))
    (is (nil? (history/token old)))
    (is (= [history/tag (str field)] token))
    (is (nil? (read-fields (dissoc input :constraint) {field current})))
    (is (= (get-in corrected [:args :coll :type])
           (receipt/decode (get (read-fields input {field current}) field) (constantly nil) (constantly nil))))
    (doseq [[row operand] [[input (assoc current :type-fn-id (ids/primitive-fn-id :sequence))]
                           [input (assoc current :source-slot-id (random-uuid))]
                           [(assoc-in input [:constraint 1 0 4 1] (str (ids/slot-id (ids/fn-id "core.hof" :every?) :pred))) current]]]
      (is (= :field-type-receipt-mismatch
             (try (read-fields row {field operand}) nil
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))


(deftest the-registry-correction-loads-its-nominal-element-through-the-branch
  (let [registry-slot (ids/slot-id (ids/fn-id "app.registry" :_anon-77360ac96318012a) :present-names)
        token [history/tag (str registry-slot)]
        nullable-text (ids/fn-id "core.refinements" :nullable-text)
        calls (atom [])]
    (is (= #{nullable-text} (nominal/references {:constraint (history/logical-body (history/resolve-token token))})))
    (is (= [:set [:union :null :text]]
           (receipt/decode token (fn [id] (swap! calls conj id) [:union :null :text]) (constantly nil))))
    (is (= [nullable-text] @calls))))


(deftest sort-accepts-sets-without-changing-archived-list-bindings
  (let [current (first (fixtures/declarations "packages/core/collections/fns.edn" #{:sort}))
        previous (assoc-in current [:args :coll] {:type '[:list a] :description "List to sort."})
        slot (ids/slot-id (ids/fn-id "core.collections" :sort) :coll)
        child {:name :sort-values :namespace "fixture" :parent :sort :args {:coll [{:value 2} {:value 1}]}}
        physical (fn [native]
                   (filterv #(#{:slot :fn-slot :binding :binding-list-item} (:kind %))
                            (parse/parse-module [native child] {})))
        rows (physical current)
        field (some #(when (= slot (:id %)) %) rows)]
    (is (= (physical previous) rows))
    (is (= 2 (count (filter #(= :binding-list-item (:kind %)) rows))))
    (is (= '[:union [:list a] [:set a]] (:after (history/resolve-token (history/token field)))))))


(deftest historical-input-membership-is-reconstructed-from-the-original-declaration
  (let [definition (first (fixtures/declarations "packages/core/collections/fns.edn" #{:contains?}))
        owner-id (ids/fn-id "core.collections" :contains?)
        field (ids/slot-id owner-id :coll)
        original (parse/parse-module [definition] {})
        member (first (filter #(and (= :fn-slot (:kind %)) (= field (:slot-id %))) original))
        slot (first (filter #(= field (:id %)) original))
        owner {:kind :fn :id owner-id}
        input (assoc (migration/input-type-record owner) :kind :fn)
        declared (assoc owner :input-type-fn-id (:id input))
        environment {:definition-by-id {owner-id definition} :records-of (constantly original) :context {:name->id {}}}
        adapt (fn [copied]
                (precise/adapt environment [{:owner owner}]
                               {:input-type-id (:id input) :declaration-records [input declared copied slot]
                                :contract {:fields [{:id field :type (get-in definition [:args :coll :type]) :type-id (:type-fn-id slot)}]}}))
        copied (migration/input-membership-record declared member)]
    (is (receipt/receipt? (:constraint (first (:declaration-records (adapt copied))))))
    (doseq [changed [(update copied :position inc) (assoc copied :id (random-uuid))]]
      (is (= :precise-field-membership-required
             (try (adapt changed) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))))))


(deftest historical-anonymous-type-belongs-to-the-descriptor-org
  (let [field (ids/slot-id (ids/fn-id "core.hof" :every?) :pred)
        input (random-uuid)
        member (ids/fn-slot-id input field)
        token [history/tag (str field)]
        before (:before (history/resolve-token token))
        type-id #(records/resolve-type-ref before {} %)
        graph (fn [org fk]
                {:fns {input {:id input :org-id org
                              :constraint [receipt/tag [[(str field) (str fk) (str member) 0 token]]]}}
                 :members {input [{:id member :fn-id input :slot-id field :position 0}]}
                 :fields {field {:id field :name "pred" :required true :type-fn-id fk}}})]
    (tenancy/with-org "acme"
                      (is (= (type-id "acme") (records/resolve-type-ref before {})))
                      (is (not= (type-id nil) (type-id "acme")))
                      (doseq [owner [nil "acme"]]
                        (is (= input (:type-id (descriptor/resolve-descriptor (graph owner (type-id owner)) input))))
                        (is (thrown? clojure.lang.ExceptionInfo
                              (descriptor/resolve-descriptor (graph owner (type-id "other")) input))))
                      (is (= "acme" (tenancy/current-org))))))
