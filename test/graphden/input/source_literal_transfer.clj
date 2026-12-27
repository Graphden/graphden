(ns graphden.input.source-literal-transfer
  "Replay every occurrence of a selected original writer's readers."
  (:require
    [graphden.executor.runtime :as runtime]))


(defn selected?
  [[kind writer] origin]
  (= [:writer kind writer []] ((juxt :kind :writer-kind :binding-id :uses) origin)))


(defn state-key
  "The original environment transfer inspects key presence, the selected
   origin and whether a value is a thunk. It never forces a value."
  [writer origin-of fn-id caller callbacks uses]
  [fn-id (into {} (map (fn [[key value]]
                         [key [(boolean (selected? writer (origin-of value))) (boolean (runtime/thunk? value))]])) caller)
   callbacks (empty? uses)])


(defn- productive-states
  [edges readers]
  (let [parents (reduce-kv (fn [m parent outgoing]
                             (reduce (fn [m [_ child]] (update m child (fnil conj #{}) parent)) m outgoing))
                           {} edges)]
    (loop [pending (vec (keys readers)) seen #{}]
      (if-let [state (peek pending)]
        (if (seen state)
          (recur (pop pending) seen)
          (recur (into (pop pending) (parents state)) (conj seen state)))
        seen))))


(defn replay
  "Expand only transitions that reach a reader. Each original use edge
   remains distinct even when its destination reuses a transfer state."
  [{:keys [root edges readers]}]
  (let [productive (productive-states edges readers)]
    (loop [pending (if (productive root) [[root [] #{}]] []) result #{} remaining 32768]
      (if-let [[state uses ancestor-ids] (peek pending)]
        (if (or (zero? remaining) (ancestor-ids state))
          {:error (if (zero? remaining) :transfer-replay-budget :transfer-replay-cycle)}
          (let [ancestor-ids (conj ancestor-ids state)]
            (recur (into (pop pending)
                         (keep (fn [[edge child]]
                                 (when (productive child) [child (conj uses edge) ancestor-ids])))
                         (get edges state))
                   (into result (map #(assoc-in % [:reader :uses] uses)) (get readers state))
                   (dec remaining))))
        {:reads result}))))
