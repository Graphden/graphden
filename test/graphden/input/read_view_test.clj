(ns graphden.input.read-view-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.read-view :as view]))


(defn- type-closure
  [root size]
  (let [types (vec (repeatedly size random-uuid))
        slots (mapv (fn [id] {:id (random-uuid) :type-fn-id id}) types)]
    {:fns (into {root {:id root}} (map #(vector % {:id %})) types)
     :fields (into {} (map (juxt :id identity)) slots)
     :members {root (mapv (fn [slot] {:slot-id (:id slot)}) slots)}
     :bindings {}}))


(defn- rejection-code
  [root snapshot]
  (try (view/collect-frozen root snapshot) nil
       (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(deftest stored-type-descriptors-have-a-separate-bounded-budget
  (let [root (random-uuid)
        snapshot (type-closure root 1024)
        others (disj (set (keys (:fns snapshot))) root)
        inheritance (assoc-in snapshot [:fns root :parent-ids] (vec others))
        stored-bodies (assoc snapshot :bindings
                             (into {} (map (fn [id] [id [{:id (random-uuid) :fn-id id}]])) others))]
    (is (= 1025 (count (:fns (view/collect-frozen root snapshot)))))
    (is (= :stored-input-function-limit (rejection-code root (type-closure root 1025))))
    (is (= :stored-input-function-limit (rejection-code root inheritance)))
    (is (= :stored-input-function-limit (rejection-code root stored-bodies)))))
