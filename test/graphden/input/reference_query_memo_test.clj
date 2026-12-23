(ns graphden.input.reference-query-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.reference-query-memo :as memo]))


(deftest only-transparent-reads-share-the-invocation-cell
  (let [anchor [[:root []] [:target]]
        via [[:root [:call]] [:target]]
        leaf [[:root [:call :nested]] [:target]]
        plan {:expressions {anchor {:op :supplied :type :any :default nil}
                            via {:op :read :type :any :source anchor}
                            leaf {:op :read :type :any :source via :enclosing-projection (first via)}}
              :value-obligations {via [:any]}
              :frame-layouts {:nested {:presence-program [{:kind :any-present :sources [via]}]}}}
        normalized (#'memo/comparable plan anchor)]
    (is (= #{anchor via leaf} (#'memo/relays plan anchor)))
    (is (= anchor (get-in normalized [:expressions leaf :source])))
    (is (= [anchor] (get-in normalized [:frame-layouts :nested :presence-program 0 :sources])))
    (is (= via (get-in plan [:expressions leaf :source])))
    (doseq [changed [(assoc-in plan [:value-obligations via] [:uuid])
                     (assoc-in plan [:container-obligations via] [:record])
                     (assoc-in plan [:expressions via :nil-when-absent?] true)
                     (assoc-in plan [:expressions via :default] nil)
                     (assoc-in plan [:expressions via :type] :text)
                     (assoc-in plan [:expressions via :enclosing-projection] [:other []])]]
      (is (= #{anchor} (#'memo/relays changed anchor))))))


(deftest mutation-or-unknown-native-does-not-share
  (let [scope [:root []]
        check (fn [effects]
                (#'memo/read-only? {} {scope {:target-id (random-uuid) :base-fn-id (random-uuid)
                                              :root-entry {:effects effects}}}))]
    (is (check #{}))
    (is (not (check #{:db})))
    (is (not (check #{:http :db})))))
