(ns graphden.input.offline-input-changes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-input-changes :as changes]))


(deftest ownership-stays-on-live-rows
  (let [[owner input branch slot] (repeatedly 4 random-uuid)
        source {:branch [{:id branch}]
                :fn-version [{:id (random-uuid) :branch-id branch :fn-id owner
                              :change-id (random-uuid) :change-revision 7}]}
        member {:id (random-uuid) :fn-id input :slot-id slot :position 0 :org-id nil}
        reader {:id (random-uuid) :fn-id owner :scope-path [] :target-path [slot] :org-id nil}
        index {:fns {owner {:input-type-fn-id input}}}
        plan (changes/install source {} index [{:member member :rows [reader]}] [owner] :test-version)
        additions (:additions plan)]
    (doseq [[current history row] [[:fn-slot :fn-slot-version member] [:input-binding :input-binding-version reader]]]
      (is (= [row] (additions current)))
      (is (= [7] (mapv :change-revision (additions history))))
      (is (not (contains? (first (additions history)) :org-id))))))
