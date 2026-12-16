(ns graphden.input.offline-execution-results-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-execution-results :as results]
    [graphden.input.offline-reader-paths :as paths]))


(deftest both-uses-of-the-pane-must-share-the-same-execution
  (let [[exec value-edge id-edge value id left right other] (repeatedly 8 random-uuid)
        targets #{[[value-edge] [value]] [[id-edge] [id]]}
        body @#'results/body
        rows (vec (for [edge [left right] [via path] targets]
                    (paths/project body exec [(into [edge] via) path])))
        calls (fn [ports]
                (#'results/callers {:by-id (zipmap [left right] (repeat {:ref-fn-id @#'results/pane}))
                                    :bindings {body ports}} exec targets))
        moves (calls rows)]
    (is (= #{[left] [right]} (set (map (comp :scope-path second :move) moves))))
    (is (= (set rows) (set (mapcat #(cons (first (:move %)) (:drop %)) moves))))
    (is (every? #(= [exec] (:target-path (second (:move %)))) moves))
    (is (thrown? clojure.lang.ExceptionInfo (calls (pop rows))))
    (is (thrown? clojure.lang.ExceptionInfo (calls (assoc-in rows [2 :projection-path] [other]))))
    (is (thrown? clojure.lang.ExceptionInfo (calls (assoc-in rows [0 :target-path] [other]))))))
