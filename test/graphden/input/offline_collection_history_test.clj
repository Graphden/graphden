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


(deftest temporary-callback-readers-retire-when-inherited
  (let [[owner callback port edge slot source] (repeatedly 6 random-uuid)
        target {:fields {port {:name "func"} slot {:name "fn-id"}}
                :by-id {edge {:ref-fn-id callback :target-path [port]}}}
        reader {:uses [edge] :slot-id slot :callbacks [[owner port callback edge]]}
        at [[owner [edge]] [slot]]
        local [[owner []] [slot]]
        route {:from at :source local :role :dependency-input :via edge}
        inherited (#'history/reader-links owner {:input-routes [route] :hidden-input-addresses #{at}})
        project (fn [links r] (#'history/missing-reader target owner {} links [[owner [source]] [slot]] :fn-id r))
        row (project {} reader)
        events (into {} (for [t [1 2]] [t {:id (random-uuid) :created-at t}]))
        history (ordinary/projection-history events [[1 [row]] [2 []]])]
    (is (= local (inherited at)))
    (is (= {} (#'history/reader-links owner {:input-routes [route] :hidden-input-addresses #{}})))
    (is (nil? (project inherited reader)))
    (is (nil? (#'history/missing-reader target owner {} {} at :fn-id reader)))
    (is (= [[edge] [slot] [source] [slot] true]
           ((juxt :scope-path :target-path :projection-scope-path :projection-path :public-root) row)))
    (is (empty? (:active history)))
    (is (= [[1 nil] [2 2]] (mapv (juxt :created-at :deleted-at) (:versions history))))
    (is (thrown? clojure.lang.ExceptionInfo (project {} (assoc reader :callbacks []))))
    (is (thrown? clojure.lang.ExceptionInfo (project {} (assoc-in reader [:callbacks 0 2] (random-uuid)))))))
