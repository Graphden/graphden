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


(deftest a-label-and-an-existing-writer-can-share-an-address
  (let [[owner field writer] (repeatedly 3 random-uuid)
        source {:fn-version [{:id (random-uuid) :branch-id (random-uuid) :fn-id owner
                              :change-id (random-uuid) :change-revision 8}]}
        label {:id (random-uuid) :fn-id owner :scope-path [] :target-path [field]
               :public-name "resolved-version" :value-present false}
        plan {:mapping {:binding-origins {[[owner []] [field]] writer}}
              :additions {:input-binding [] :input-binding-version []}}
        idx {:by-id {writer {:id writer}}}
        installed (changes/install-labels source plan idx [label])]
    (is (= (:mapping plan) (:mapping installed)))
    (is (= [label] (get-in installed [:additions :input-binding])))
    (is (= 8 (get-in installed [:additions :input-binding-version 0 :change-revision])))
    (is (thrown? clojure.lang.ExceptionInfo (changes/install-labels source plan idx [(assoc label :id writer)])))))
