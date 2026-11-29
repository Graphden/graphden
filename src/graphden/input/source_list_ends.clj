(ns graphden.input.source-list-ends
  "Prove an empty generated continuation from an original, fixed list use."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]))


(def ^:private zipmap-id (ids/fn-id "core.collections" :zipmap))
(def ^:private zipmap-slots (set (map #(ids/slot-id zipmap-id %) [:keys :vals])))
(def ^:private sub-id (ids/fn-id "core.arithmetic" :sub))
(def ^:private sub-slot (ids/slot-id sub-id :nums))


(defn- original-prefix?
  [graph rows {:keys [owner-id target-id binding-id tail items] :as fragment}]
  (let [row (get rows target-id)]
    (and (= :open tail) (seq items) (empty? (:scope-path fragment))
         (= [target-id] (:target-path fragment))
         (= [binding-id owner-id target-id] ((juxt :id :fn-id :slot-id) row))
         (true? (:list-append row))
         (nil? (:list-closed row))
         (migration/same-edn? (builder/compiler-items fragment) (get-in graph [:items-by-binding binding-id])))))


(defn- fixed-operands?
  [parent fragments]
  (cond
    (= parent zipmap-id)
    (and (= zipmap-slots (set (map :target-id fragments)))
         (= 2 (count fragments)) (apply = (map (comp count :items) fragments))
         (every? #(and (= :value (:kind %)) (string? (:value %))) (mapcat :items fragments)))

    (= parent sub-id)
    (let [[{:keys [target-id items]} :as operands] fragments]
      (and (= sub-slot target-id) (= 1 (count operands)) (= 2 (count items))
           (every? #(or (and (= :value (:kind %)) (integer? (:value %)))
                        (and (= :ref (:kind %)) (nil? (:type %)))) items)))

    :else false))


(defn- fixed-owner?
  [graph owner parent prefixes rows]
  (let [slots (set (map :target-id prefixes))]
    (and (empty? (get-in graph [:children-by-fn owner]))
         (fixed-operands? parent prefixes) (= slots (set (keys rows)))
         (every? (partial original-prefix? graph rows) prefixes)
         (not-any? (comp slots :slot-id) (surface/surface-entries owner graph)))))


(defn certificates
  "Recover empty tails only for complete, unchanged prefixes of audited
   native operands. Retain the exact original inbound reference identities."
  [graph incoming fragments]
  (when graph
    (into {}
          (mapcat (fn [[owner prefixes]]
                    (let [[parent :as parents] (get-in graph [:fn-map owner :parent-ids])
                          rows (into {} (map (juxt :slot-id identity)) (get-in graph [:bindings-by-fn owner]))]
                      (when (and (= 1 (count parents)) (fixed-owner? graph owner parent prefixes rows))
                        (let [uses (into #{} (comp (filter #(= :ref-fn-id (:kind %))) (map (comp :id :row))) (get @incoming owner))]
                          (map (fn [{:keys [builder-id target-id]}]
                                 [builder-id {:origin (builder/origin owner target-id) :uses uses
                                              :polymorphic? (= parent zipmap-id)}])
                               prefixes))))))
          (group-by :owner-id fragments))))
