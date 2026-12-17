(ns graphden.input.stored-value-program-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.stored-value-program :as program]))


(deftest detached-calls-preserve-only-the-checked-argument
  (let [eligible? (partial #'program/independent-reference? #{:call :other} :arg :callee)
        declaration {:scope-path [:outer :call] :target-path [:arg] :public-root true :value-present false}
        projection (assoc declaration :expression-kind "projection"
                          :projection-scope-path [:outer :other] :projection-path [:arg])]
    (is (eligible? declaration))
    (is (eligible? projection))
    (doseq [row [(assoc declaration :value-present true)
                 (dissoc declaration :public-root)
                 (assoc declaration :terminal false)
                 (assoc declaration :resolver-fn-id :callee)
                 (assoc projection :projection-path [:private])
                 (assoc projection :projection-scope-path [:other :nested])
                 (assoc projection :scope-path [:other :call])
                 (assoc projection :target-path [:arg :nested])
                 (assoc projection :type-override-fn-id :type)]]
      (is (not (eligible? row)) (pr-str row)))))
