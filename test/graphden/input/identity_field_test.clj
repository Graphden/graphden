(ns graphden.input.identity-field-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.compile :as compile]))


(deftest a-public-identity-checks-a-uuid-without-invoking-it
  (let [address [[(random-uuid) []] [(random-uuid)]]
        route {:kind :input-field :address address :type :fn-ref :completion-type :fn-ref}
        build #(#'compile/field-validator {:public-input {:routes {[:service] %}}} {} address [:fn-ref])
        validate (build route)
        id (random-uuid)
        called (atom false)]
    (is (= id (validate id)))
    (doseq [invalid [nil (str id) (fn [] (reset! called true))]]
      (is (thrown? clojure.lang.ExceptionInfo (validate invalid))))
    (is (false? @called))
    (doseq [changed [{:kind :reference-inputs} {:type :uuid} {:completion-type :any}
                     {:address [[(random-uuid) []] [(random-uuid)]]}]]
      (is (thrown? clojure.lang.ExceptionInfo (build (merge route changed)))))))
