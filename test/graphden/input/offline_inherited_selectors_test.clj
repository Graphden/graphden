(ns graphden.input.offline-inherited-selectors-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback]
    [graphden.input.callback-storage :as storage]
    [graphden.input.migration :as migration]
    [graphden.input.offline-inherited-selectors :as selectors]))


(deftest moving-a-selector-preserves-the-physical-key-and-fallback
  (let [[handler route writer record field physical input-alias edge fallback] (repeatedly 9 random-uuid)
        lookup #(migration/derived-id :callback-envelope-lookup handler [edge] [%])
        family (fn [id] (into #{id} (map #(storage/operand-id id %)) storage/ports))
        id (lookup field)
        row {:id id :fn-id handler :ref-fn-id callback/selector-id :target-path [field] :scope-path [edge]}
        receipt (callback/declaration writer route record (family id) {})
        encoded [(str id) ["uuid" (str physical)] nil [1 (str fallback)]]
        original (callback/pack {:constraint receipt} [encoded])
        move #(#'selectors/selection %1 %2 input-alias physical)
        result (move original row)
        next-id (lookup input-alias)]
    (is (= (assoc row :id next-id :target-path [input-alias]) (:row result)))
    (is (= [[writer route record (family next-id) {}]] (callback/entries result)))
    (is (= [(assoc encoded 0 (str next-id))] (get-in result [:constraint 2])))
    (is (thrown? clojure.lang.ExceptionInfo (move original (assoc row :scope-path []))))
    (is (thrown? clojure.lang.ExceptionInfo (move (assoc-in original [:constraint 2 0 1] ["uuid" (str input-alias)]) row)))
    (is (thrown? clojure.lang.ExceptionInfo (move (assoc-in original [:constraint 2 0 3] nil) row)))
    (is (thrown? clojure.lang.ExceptionInfo (move (update-in original [:constraint 1 0 3] pop) row)))))
