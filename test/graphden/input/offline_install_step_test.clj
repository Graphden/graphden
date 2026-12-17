(ns graphden.input.offline-install-step-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-install-step :as step]))


(deftest only-identical-explicit-nils-can-share-a-default
  (let [[owner root a b field] (repeatedly 5 random-uuid)
        row {:id (random-uuid) :fn-id owner :scope-path [root a] :target-path [field]
             :expression-kind "value" :value-present true :value nil}
        copy (assoc row :id (random-uuid) :scope-path [root b])
        propose #(#'step/move-default [[owner [root]] [row %]])
        {:keys [move] removals :drop} (propose copy)]
    (is (= #{row copy} (set (cons (first move) removals))))
    (is (= (assoc (first move) :scope-path [root]) (second move)))
    (doseq [changed [{:value false} {:value-present false} {:target-path [(random-uuid)]}
                     {:ref-fn-id (random-uuid)}]]
      (is (thrown? clojure.lang.ExceptionInfo (propose (merge copy changed)))))))
