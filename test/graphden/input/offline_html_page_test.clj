(ns graphden.input.offline-html-page-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-html-page :as page]))


(deftest positional-readers-appear-at-the-original-list-item
  (let [[first-cut between last-cut later] (map #(java.util.Date. %) (range 4))
        timeline {:cuts (sorted-set first-cut between last-cut later)
                  :graph {first-cut #{:direct} between #{:direct}
                          last-cut #{:direct :item} later #{:direct :item}}}
        starts {:direct first-cut :item last-cut}
        check (fn [history events]
                (with-redefs-fn {#'page/positional-reads (fn [sites _ _] sites)}
                  #(#'page/observed-readers history :owner :writer events)))]
    (is (= #{:direct :item} (check timeline starts)))
    (is (nil? (check timeline (assoc starts :item first-cut))))
    (is (nil? (check timeline (assoc starts :item later))))
    (is (nil? (check (update timeline :cuts disj last-cut) starts)))
    (is (nil? (check (assoc-in timeline [:graph between] #{}) starts)))
    (is (nil? (check (assoc-in timeline [:graph later] #{:direct :other}) starts)))))
