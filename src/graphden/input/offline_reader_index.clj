(ns graphden.input.offline-reader-index
  "Share immutable lookup entries between successive offline reader graphs."
  (:require
    [graphden.executor.compile.lookups :as lookups]))


(defn- changes
  [histories kind cut-of]
  (reduce-kv (fn [out id events]
               (reduce #(update %1 (cut-of %2) (fnil conj #{}) id) out events))
             {} (histories kind)))


(defn- detach
  [index parent id]
  (let [remaining (disj (index parent) id)]
    (if (seq remaining) (assoc index parent remaining) (dissoc index parent))))


(defn- functions
  [{:keys [fn-map children-by-fn fn-typed-fn-ids] :as graph} changed rows]
  (let [removed (reduce (fn [out id]
                          (reduce #(detach %1 %2 id) out (:parent-ids (fn-map id))))
                        children-by-fn changed)
        added (into {} (map (juxt :id identity)) rows)]
    (assoc graph
           :fn-map (into (reduce dissoc fn-map changed) added)
           :children-by-fn (merge-with into removed (lookups/children-by-fn added))
           :fn-typed-fn-ids (into (reduce disj fn-typed-fn-ids changed)
                                  (lookups/compute-fn-typed-fn-ids {:fn-map added})))))


(defn- replace-groups
  [index changed old rows owner order]
  (let [groups (group-by owner rows)
        touched (into (set (keys groups)) (map owner) old)]
    (reduce (fn [out k]
              (let [retained (remove (comp changed :id) (index k))
                    current (into [] (sort-by order (concat retained (groups k))))]
                (if (seq current) (assoc out k current) (dissoc out k))))
            index touched)))


(defn- bindings
  [{:keys [bindings-by-fn binding-by-fn-slot] :as graph} changed old rows order]
  (let [address (juxt :fn-id :slot-id)
        groups (replace-groups bindings-by-fn changed old rows :fn-id (comp order :id))
        affected (set (map :fn-id (concat old rows)))]
    ;; A duplicate address keeps the last visible writer in source order.
    (assoc graph :bindings-by-fn groups
           :binding-by-fn-slot (into (reduce dissoc binding-by-fn-slot (map address old))
                                     (map (juxt address identity))
                                     (mapcat groups affected)))))


(defn- step
  [state kind changed rows order]
  (let [old (keep (:visible state) changed)
        graph (:graph state)
        updated (case kind
                  :fn (functions graph changed rows)
                  :binding (bindings graph changed old rows order)
                  :binding-list-item
                  (update graph :items-by-binding replace-groups changed old rows :binding-id (juxt :position :id)))]
    {:visible (into (reduce dissoc (:visible state) changed) (map (juxt :id identity)) rows)
     :graph updated}))


(defn- group-index
  [source histories kind resolve-at cut-of]
  (let [rows (source kind)
        order (zipmap (map :id rows) (range))
        fixed (remove (comp (histories kind) :id) rows)
        keys-used (case kind
                    :fn [:fn-map :children-by-fn :fn-typed-fn-ids]
                    :binding [:bindings-by-fn :binding-by-fn-slot]
                    :binding-list-item [:items-by-binding])
        empty-index (select-keys (lookups/build-lookups {}) keys-used)
        initial (step {:visible {} :graph empty-index} kind #{} fixed order)]
    (second
      (reduce (fn [[state timeline] [cut ids]]
                (let [subset (keep #(when-let [pos (order %)] (nth rows pos)) ids)
                      next-state (step state kind ids (resolve-at kind subset cut) order)]
                  [next-state (assoc timeline cut (:graph next-state))]))
              [initial (sorted-map nil (:graph initial))]
              (sort-by key (changes histories kind cut-of))))))


(defn- at
  [timeline cut]
  (val (first (rsubseq timeline <= cut))))


(defn build
  "Index the historical graphs only. The latest graph has no archived rows.
   Memberships affect name, rename and first-owner lookups together, so rebuild
   their small index at membership changes using the standard compiler."
  [source histories resolve-at cut-of]
  (let [groups (mapv #(group-index source histories % resolve-at cut-of) [:fn :binding :binding-list-item])
        memberships (into (sorted-set) (keys (changes histories :fn-slot cut-of)))
        slots (memoize (fn [cut]
                         (lookups/build-lookups {:slots (:slot source)
                                                 :fn-slots (if cut
                                                             (resolve-at :fn-slot (:fn-slot source) cut)
                                                             (remove (comp (:fn-slot histories) :id) (:fn-slot source)))})))]
    (fn [cut]
      (let [members (slots (first (rsubseq memberships <= cut)))]
        ;; Never share mutable traversal caches between two revisions.
        (into (reduce #(into %1 (at %2 cut)) members groups) (lookups/per-fn-caches))))))
