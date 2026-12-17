(ns graphden.executor.structural-contracts
  "Canonical source-only constructor interfaces. These contracts validate
   declarations; they neither grant source access nor extend browser calls."
  (:require
    [graphden.executor.browser-contracts :as contracts]))


(defn matches?
  "Check an additional source-only operation's exact packaged declaration.
   The caller must already have authorized every supplied source row."
  [id graph]
  (when-let [contract (get (contracts/operation-contracts) id)]
    (let [junctions (filter #(= id (:fn-id %)) (:fn-slots graph))
          slot-ids (into #{} (map :slot-id) junctions)]
      (contracts/matches? contract
                          (first (filter #(= id (:id %)) (:fns graph)))
                          (filter #(contains? slot-ids (:id %)) (:slots graph))
                          junctions
                          (filter #(= id (:fn-id %)) (:bindings graph))))))


(defn operation-ids
  []
  (set (keys (contracts/operation-contracts))))
