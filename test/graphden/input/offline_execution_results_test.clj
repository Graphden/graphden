(ns graphden.input.offline-execution-results-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-execution-items :as items]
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


(deftest checked-grouping-key-preserves-only-the-original-item-port
  (let [getter @#'items/getter
        callback @#'items/callback
        edge @#'items/key-id
        item @#'items/item
        source {getter {:namespace-id (random-uuid)}}
        extra (#'items/checked-key {:fns source} {:id (random-uuid)})
        old {:id edge :fn-id @#'items/group-id :slot-id (random-uuid) :ref-fn-id getter :value-present false}
        index #(into {} (map (juxt :id identity)) %)
        context {:source-rows {edge old}
                 :functions (merge source (index (:fn extra)))
                 :members (group-by :fn-id (:fn-slot extra))
                 :rows (assoc (index (:input-binding extra)) edge (assoc (migration/path-binding {} old false) :ref-fn-id callback))}
        [fetch literal relay] (map :id (:input-binding extra))
        matches? #(items/checked-key-port? % edge getter callback item)
        other (random-uuid)]
    (is (matches? context))
    (is (not (matches? (update context :functions dissoc getter))))
    (is (not (items/checked-key-port? context edge getter callback other)))
    (is (not (matches? (assoc-in context [:source-rows edge :ref-fn-id] other))))
    (is (not (matches? (assoc-in context [:rows edge :target-path] [other]))))
    (is (not (matches? (assoc-in context [:rows fetch :ref-fn-id] other))))
    (is (not (matches? (assoc-in context [:rows literal :value] :text))))
    (is (not (matches? (assoc-in context [:rows relay :projection-path] [other]))))
    (is (not (matches? (assoc-in context [:functions callback :lambda-params] ["other"]))))
    (is (not (matches? (assoc context :members {}))))
    (is (not (matches? (assoc-in context [:rows other] {:id other :fn-id callback}))))))
