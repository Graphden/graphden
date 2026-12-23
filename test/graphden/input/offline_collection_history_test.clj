(ns graphden.input.offline-collection-history-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-collection-history :as history]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.packages.records.ids :as ids]))


(deftest historical-callee-determines-the-first-relay
  (let [[owner slot edge list-id item leaf old new input] (repeatedly 9 random-uuid)
        target {:fields {slot {:name "selected" :type-fn-id (ids/primitive-fn-id :any)}}
                :fns {old {:input-type-fn-id input}}
                :members {input [{:slot-id slot}]}
                :by-id {edge {:ref-fn-id new}}}
        entry {:slot-id slot :captured? true :ext-name :selected}
        reader {:uses [edge item] :slot-id slot :fn-id leaf}
        route (fn [callee destination]
                (#'history/route target {edge {:ref-fn-id callee} item {:binding-id list-id :ref-fn-id destination}}
                                 owner entry reader))
        a (route old leaf)
        b (route new leaf)
        stamps (into {} (for [t [1 2 3]] [t {:id (random-uuid) :created-at t :change-revision t}]))
        result (ordinary/projection-history stamps [[1 [a]] [2 [b]] [3 [a]]])]
    (is (= [edge] (:scope-path a)))
    (is (= [edge list-id item] (:scope-path b)))
    (is (nil? (route old new)))
    (is (= {(:id a) a} (:active result)))
    (is (= 2 (count (:rows result))))
    (is (= [[1 nil] [2 nil] [2 2] [3 nil] [3 3]]
           (mapv (juxt :change-revision :deleted-at) (:versions result))))
    (is (= 5 (count (set (map :id (:versions result))))))))
