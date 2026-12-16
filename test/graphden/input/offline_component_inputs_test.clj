(ns graphden.input.offline-component-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-component-inputs :as components]))


(deftest component-getters-share-one-compatible-record-and-one-default
  (let [[owner carrier a b ta tb ka kb default record any] (repeatedly 11 random-uuid)
        index {:fns {owner {:input-type-fn-id carrier} a {:input-type-fn-id ta} b {:input-type-fn-id tb}}
               :members {carrier [{:position 3}] ta [{:slot-id ka} {:slot-id default}] tb [{:slot-id kb} {:slot-id default}]}
               :fields {ka {:name "input" :type-fn-id record :required false}
                        kb {:name "input" :type-fn-id record :required false}
                        default {:name "default" :type-fn-id any :required false}}}
        writers [{:id (random-uuid) :ref-fn-id a} {:id (random-uuid) :ref-fn-id b}]
        propose #(#'components/getter-fields % owner writers)
        [input fallback] (propose index)]
    (is (= [4 5] (mapv #(get-in % [:member :position]) [input fallback])))
    (is (= [[ka] [kb]] (mapv :target-path (:rows input))))
    (is (= #{[(first (sort [ka kb]))]} (set (map :projection-path (:rows input)))))
    (is (= [[default] [default]] (mapv :projection-path (:rows fallback))))
    (is (thrown? clojure.lang.ExceptionInfo (propose (assoc-in index [:fields ka :type-fn-id] any))))
    (is (thrown? clojure.lang.ExceptionInfo (propose (assoc-in index [:fields kb :required] true))))))
