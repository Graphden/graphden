(ns graphden.input.offline-history-restore-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-history-restore :as history]))


(deftest only-request-readers-of-the-same-handler-can-share-a-projection
  (let [[owner fn-edge a b request] (repeatedly 5 random-uuid)
        row {:id (random-uuid) :fn-id owner :scope-path [fn-edge a] :target-path [a]
             :expression-kind "projection" :projection-scope-path [] :projection-path [request] :value-present false}
        copy (assoc row :id (random-uuid) :scope-path [fn-edge b] :target-path [b])
        propose #(#'history/move-input {:request request} [[owner [fn-edge] :request] [row %]])
        {:keys [move] removals :drop} (propose copy)]
    (is (= #{row copy} (set (cons (first move) removals))))
    (is (= [[fn-edge] [request]] ((juxt :scope-path :target-path) (second move))))
    (doseq [changed [{:projection-scope-path [a]} {:projection-path [b]} {:expression-kind "value"}]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'history/move-input {:request request} [[owner [fn-edge] :request] [row (merge copy changed)]]))))))
