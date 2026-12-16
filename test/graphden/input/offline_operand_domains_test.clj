(ns graphden.input.offline-operand-domains-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-operand-domains :as operands]
    [graphden.packages.records.ids :as ids]))


(deftest only-the-declared-list-arm-can-supply-the-nullable-collection
  (let [domain [:list [:map :keyword :any]]
        argument {:type [:union :null domain] :type-id (ids/primitive-fn-id :any)}
        policy {:nullable? true :type domain}
        matches? #(#'operands/registry-argument? %1 %2 %3)]
    (is (matches? policy domain argument))
    (is (not (matches? nil domain argument)))
    (is (not (matches? policy [:list :text] argument)))
    (is (not (matches? policy domain (assoc argument :type-id (ids/primitive-fn-id :sequence)))))
    (is (not (matches? policy domain (assoc argument :type [:union :null domain :text]))))))
