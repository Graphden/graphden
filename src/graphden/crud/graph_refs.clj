(ns graphden.crud.graph-refs
  "Structural fn references in a viewer-visible graph dump. Both Used-by and
   root traversal consume this edge list so a new reference kind cannot appear
   in one view while remaining invisible in the other.")


(defn- visit-declarations!
  [fns fn-slots slot-by-id edge target-id]
  (let [input-owners (delay (group-by :input-type-fn-id (filter :input-type-fn-id fns)))]
    (doseq [[k kind] [[:base-fn-id :base-of] [:element-fn-id :element-of]
                      [:input-type-fn-id :input-of] [:return-type-fn-id :return-of]]
            row fns
            :let [type-id (k row)]
            :when (and type-id (or (nil? target-id) (= target-id type-id)))]
      (edge (:id row) type-id kind nil))
    (doseq [{:keys [fn-id slot-id]} fn-slots
            :let [slot (get slot-by-id slot-id)
                  type-id (:type-fn-id slot)]
            :when (and type-id (or (nil? target-id) (= target-id type-id)))]
      (if-let [callers (get @input-owners fn-id)]
        (doseq [caller callers]
          (edge (:id caller) type-id :slot-of (:name slot)))
        (edge fn-id type-id :slot-of (:name slot))))))


(defn- visit-edges!
  "Traverse only references of owners present in the viewer's graph."
  [{:keys [fns slots fn-slots input-bindings]} execution-only? target-id emit!]
  (let [visible-owners (into #{} (map :id) fns)
        slot-by-id (when (or (seq input-bindings) (not execution-only?))
                     (into {} (map (juxt :id identity)) slots))
        edge (fn [owner target kind slot-name]
               (when (and target (contains? visible-owners owner))
                 (emit! owner target kind slot-name)))]
    (doseq [{:keys [id parent-ids]} fns
            parent parent-ids]
      (edge id parent :parent-of nil))
    (doseq [{:keys [fn-id target-path ref-fn-id resolver-fn-id type-override-fn-id]} input-bindings]
      (let [field (peek target-path)
            id (if (string? field) (parse-uuid field) field)
            label (:name (slot-by-id id))]
        (edge fn-id ref-fn-id :ref-of label)
        (edge fn-id resolver-fn-id :resolver-of label)
        (when (and (not execution-only?) (or (nil? target-id) (= target-id type-override-fn-id)))
          (edge fn-id type-override-fn-id :binding-of label))))
    (when-not execution-only?
      (visit-declarations! fns fn-slots slot-by-id edge target-id))))


(defn- collect-edges
  [graph execution-only? target-id]
  (let [result (java.util.LinkedHashSet.)]
    (visit-edges! graph execution-only? target-id
                  (fn [owner target kind slot-name]
                    (java.util.Set/.add result (cond-> {:fn-id owner :target-id target :kind kind}
                                                 slot-name (assoc :slot-name slot-name)))))
    (vec result)))


(defn edges
  "All visible semantic uses, including declaration and type dependencies."
  [graph]
  (collect-edges graph false nil))


(defn execution-edges
  "Only parents, references and resolvers contribute to reverse counts.
   Never expand the shared input declarations for those counts."
  [graph]
  (collect-edges graph true nil))


(defn usage-edges
  "Keep every execution edge for shortest paths. Declaration and type
   override edges matter only when they point at the requested identity."
  [graph target-id]
  (collect-edges graph false target-id))


(defn by-source
  "Owner fn-id -> referenced fn-ids. Traversal treats every edge kind equally."
  [graph]
  (let [index (java.util.HashMap.)]
    (visit-edges! graph false nil
                  (fn [owner target _ _]
                    (java.util.Map/.put index owner (conj (java.util.Map/.getOrDefault index owner #{}) target))))
    (into {} index)))


(defn execution-link?
  [edge]
  (contains? #{:parent-of :ref-of :resolver-of} (:kind edge)))


(defn shortest-path
  "The shortest visible execution path from any supplied root to `target-id`.
   Each step after the root names the incoming edge. nil means that the
   supplied roots have no visible structural path; callers decide whether
   dynamic selection or concealed source makes that result unknown."
  ([graph roots target-id]
   (shortest-path graph roots target-id (edges graph)))
  ([graph roots target-id links]
   (let [visible (into #{} (map :id) (:fns graph))
         roots (->> roots (filter visible) distinct (sort-by str) vec)
         adjacent (->> links
                       (filter execution-link?)
                       (filter #(contains? visible (:target-id %)))
                       (group-by :fn-id)
                       (reduce-kv (fn [index id links]
                                    (assoc index id
                                           (sort-by (juxt (comp str :target-id)
                                                          :kind :slot-name)
                                                    links)))
                                  {}))]
     (when (contains? visible target-id)
       (loop [queue (into clojure.lang.PersistentQueue/EMPTY roots)
              parents (into {} (map (fn [root] [root nil])) roots)]
         (when-let [current (peek queue)]
           (if (= current target-id)
             (loop [id current path ()]
               (if-let [{:keys [from kind slot-name]} (get parents id)]
                 (recur from
                        (conj path (cond-> {:fn-id id :kind kind}
                                     slot-name (assoc :slot-name slot-name))))
                 (vec (conj path {:fn-id id}))))
             (let [[queue parents]
                   (reduce (fn [[pending seen] {:keys [target-id kind slot-name]}]
                             (if (contains? seen target-id)
                               [pending seen]
                               [(conj pending target-id)
                                (assoc seen target-id
                                       {:from current :kind kind
                                        :slot-name slot-name})]))
                           [(pop queue) parents]
                           (get adjacent current))]
               (recur queue parents)))))))))
